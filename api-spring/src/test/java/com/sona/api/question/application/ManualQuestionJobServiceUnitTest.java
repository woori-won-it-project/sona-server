package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.error.*;
import com.sona.api.question.domain.Question;
import com.sona.api.review.domain.Review;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ManualQuestionJobServiceUnitTest {
    private final ManualQuestionJobs jobs = mock(ManualQuestionJobs.class);
    private final ManualQuestionService questions = mock(ManualQuestionService.class);
    private final ManualQuestionJobService service = new ManualQuestionJobService(jobs, questions, new ObjectMapper());
    private final UUID id = UUID.randomUUID();
    private final ManualQuestionJobs.Job job =
            new ManualQuestionJobs.Job(id, 12, 7, 23L, "Does the policy cover it?", null, "RUNNING", null, null, null);

    @Test
    void duplicateSubmissionReusesJobButDifferentEditIsRejected() {
        when(questions.ownedReviewId(7L, 23L)).thenReturn(12L);
        when(jobs.active(12)).thenReturn(Optional.of(job));

        assertThat(service.submit(7, null, 23L, job.text()).jobId()).isEqualTo(id);
        assertThatThrownBy(() -> service.submit(7, null, 23L, "Different question?"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.REVIEW_PROCESSING));
        assertThat(service.active(7, 12))
                .contains(new ManualQuestionJobService.ActiveJob(id, "RUNNING", 23L, job.text()));
        assertThat(service.active(8, 12)).isEmpty();
        verify(questions, times(2)).lockQuestion(12L, 23L);
        verify(jobs, never()).insert(any(), anyLong(), anyLong(), any(), anyString(), any());
    }

    @Test
    void newSubmissionSnapshotsReviewAndValidatesLengthInCodePoints() {
        var review = mock(Review.class);
        var updated = java.time.LocalDateTime.of(2026, 2, 3, 4, 5);
        when(review.getUpdatedAt()).thenReturn(updated);
        when(questions.lockEditableReview(7L, 12L)).thenReturn(review);
        String text = "😀".repeat(150);

        var pending = service.submit(7, 12L, null, text);

        assertThat(pending.state()).isEqualTo("PENDING");
        verify(jobs).insert(pending.jobId(), 12, 7, null, text, updated);
        assertThatThrownBy(() -> service.submit(7, 12L, null, text + "?"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getDetails()).containsEntry("reason", "QUESTION_TOO_LONG"));
    }

    @Test
    void ownerCanReadFailureDetailsAndMalformedDetailsDoNotHideStatus() {
        var failed = new ManualQuestionJobs.Job(
                id,
                12,
                7,
                23L,
                job.text(),
                null,
                "FAILED",
                null,
                "QUESTION_VALIDATION_FAILED",
                "{\"reason\":\"unsupported\"}");
        var malformed =
                new ManualQuestionJobs.Job(id, 12, 7, 23L, job.text(), null, "FAILED", null, "INTERNAL_ERROR", "{");
        when(jobs.find(id)).thenReturn(Optional.of(failed), Optional.of(malformed), Optional.of(failed));

        assertThat(service.status(7, id).failureDetails()).containsEntry("reason", "unsupported");
        assertThat(service.status(7, id).failureDetails()).isNull();
        assertThatThrownBy(() -> service.status(8, id))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    void workerUsesTheClaimedAttemptAndNeverOverwritesReplacement() {
        when(jobs.start(eq(id), any())).thenReturn(true);
        when(jobs.find(id)).thenReturn(Optional.of(job));
        var saved = mock(Question.class);
        when(saved.getId()).thenReturn(99L);
        doAnswer(invocation -> {
                    invocation.<Consumer<Question>>getArgument(1).accept(saved);
                    return null;
                })
                .when(questions)
                .executeJob(eq(job), any());

        service.run(id);

        var order = inOrder(jobs, questions);
        var attempt = org.mockito.ArgumentCaptor.forClass(UUID.class);
        order.verify(jobs).start(eq(id), attempt.capture());
        order.verify(jobs).find(id);
        order.verify(questions).executeJob(eq(job), any());
        order.verify(jobs).finish(id, attempt.getValue(), 99L, null, null);
        order.verifyNoMoreInteractions();
    }

    @Test
    void recordsBusinessStatusAndUnexpectedFailures() {
        when(jobs.start(eq(id), any())).thenReturn(true);
        when(jobs.find(id)).thenReturn(Optional.of(job));
        doThrow(new BusinessException(ErrorCode.QUESTION_VALIDATION_FAILED, Map.of("reason", "unsupported")))
                .doThrow(new ManualQuestionService.InvalidQuestionStatus())
                .doThrow(new IllegalStateException("failed"))
                .when(questions)
                .executeJob(eq(job), any());

        service.run(id);
        service.run(id);
        service.run(id);

        verify(jobs)
                .finish(eq(id), any(), isNull(), eq("QUESTION_VALIDATION_FAILED"), eq("{\"reason\":\"unsupported\"}"));
        verify(jobs).finish(eq(id), any(), isNull(), eq("INVALID_QUESTION_STATUS"), isNull());
        verify(jobs).finish(eq(id), any(), isNull(), eq("INTERNAL_ERROR"), isNull());
    }
}
