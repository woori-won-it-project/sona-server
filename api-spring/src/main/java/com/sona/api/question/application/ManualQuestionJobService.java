package com.sona.api.question.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
public class ManualQuestionJobService {
    private final ManualQuestionJobs jobs;
    private final ManualQuestionService questions;
    private final ObjectMapper mapper;

    ManualQuestionJobService(ManualQuestionJobs jobs, ManualQuestionService questions, ObjectMapper mapper) {
        this.jobs = jobs;
        this.questions = questions;
        this.mapper = mapper;
    }

    @Transactional
    public Status submit(long memberId, Long reviewId, Long questionId, String text) {
        long targetReview = questionId == null ? reviewId : questions.ownedReviewId(memberId, questionId);
        var review = questions.lockEditableReview(memberId, targetReview);
        if (questionId != null) {
            questions.lockQuestion(targetReview, questionId);
        }
        if (text.codePointCount(0, text.length()) > 150) {
            throw new BusinessException(ErrorCode.QUESTION_VALIDATION_FAILED, Map.of("reason", "QUESTION_TOO_LONG"));
        }
        var active = jobs.active(targetReview);
        if (active.isPresent()) {
            var existing = active.get();
            if (Objects.equals(existing.questionId(), questionId)
                    && existing.text().equals(text)) {
                return toStatus(existing);
            }
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }
        UUID id = UUID.randomUUID();
        jobs.insert(id, targetReview, memberId, questionId, text, review.getUpdatedAt());
        return new Status(id, "PENDING", null, null, null);
    }

    /**
     * 검수에서 아직 끝나지 않은(PENDING·QUEUED·RUNNING) 작업. 검수 상세의 activeManualQuestionJob 용으로, 검수 소유자 확인은 부르는 쪽이 한다.
     * 질문 원문은 작업이 끝나면 지워지므로 진행 중일 때만 있다.
     */
    @Transactional(readOnly = true)
    public Optional<ActiveJob> active(long memberId, long reviewId) {
        return jobs.active(reviewId)
                .filter(job -> job.memberId() == memberId)
                .map(job -> new ActiveJob(job.id(), job.state(), job.questionId(), job.text()));
    }

    public record ActiveJob(UUID jobId, String status, Long questionId, String questionText) {}

    public Status status(long memberId, UUID id) {
        return jobs.find(id)
                .filter(job -> job.memberId() == memberId)
                .map(this::toStatus)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    public void run(UUID id) {
        UUID attempt = UUID.randomUUID();
        if (!jobs.start(id, attempt)) {
            return;
        }
        var job = jobs.find(id).orElse(null);
        if (job == null) {
            return;
        }
        try {
            questions.executeJob(job, saved -> {
                if (!jobs.finish(id, attempt, saved.getId(), null, null)) {
                    throw new LeaseExpired();
                }
            });
        } catch (LeaseExpired ignored) {
            // A replacement attempt owns the job. This attempt's write transaction rolled back.
        } catch (BusinessException failure) {
            fail(id, attempt, failure.getErrorCode(), failure.getDetails());
        } catch (ManualQuestionService.InvalidQuestionStatus failure) {
            fail(id, attempt, ErrorCode.INVALID_QUESTION_STATUS, null);
        } catch (RuntimeException failure) {
            log.error(
                    "Manual question job failed jobId={} type={}",
                    id,
                    failure.getClass().getSimpleName());
            fail(id, attempt, ErrorCode.INTERNAL_ERROR, null);
        }
    }

    private void fail(UUID id, UUID attempt, ErrorCode code, Map<String, Object> details) {
        jobs.finish(id, attempt, null, code.name(), encodeDetails(details));
    }

    private String encodeDetails(Map<String, Object> details) {
        try {
            return details == null ? null : mapper.writeValueAsString(details);
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }

    private Status toStatus(ManualQuestionJobs.Job job) {
        Map<String, Object> details = null;
        if (job.failureDetails() != null) {
            try {
                details = mapper.readValue(job.failureDetails(), new TypeReference<>() {});
            } catch (JsonProcessingException ignored) {
                log.warn("Invalid manual question job error details jobId={}", job.id());
            }
        }
        return new Status(
                job.id(),
                job.state(),
                job.resultQuestionId(),
                job.failureCode() == null ? null : ErrorCode.valueOf(job.failureCode()),
                details);
    }

    public record Status(
            UUID jobId, String state, Long questionId, ErrorCode failureCode, Map<String, Object> failureDetails) {}

    private static final class LeaseExpired extends RuntimeException {}
}
