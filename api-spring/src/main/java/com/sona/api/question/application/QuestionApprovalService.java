package com.sona.api.question.application;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.question.domain.QuestionStatus;
import com.sona.api.review.domain.ReviewStep;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class QuestionApprovalService {

    private final QuestionReviewEditing editing;
    private final QuestionRepository questions;
    private final QuestionOptionRepository options;
    private final QuestionApprovalChecker approvalChecker;

    @Transactional
    public ApprovalResult approve(Long memberId, Long questionId, String correctOptionKey) {
        Long reviewId = questions
                .findOwnedReviewId(memberId, questionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        editing.lock(memberId, reviewId, ReviewStep.ANSWER_APPROVE, ReviewStep.PERSONA_SELECT);

        List<Question> rows = questions.findByReviewIdOrderByIdAsc(reviewId);
        Question question = rows.stream()
                .filter(row -> row.getId().equals(questionId))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (question.getStatus() != QuestionStatus.SELECTED && question.getStatus() != QuestionStatus.APPROVED) {
            throw new BusinessException(ErrorCode.INVALID_QUESTION_STATUS);
        }
        List<QuestionOption> questionOptions =
                options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(List.of(questionId));
        editing.validateOptions(questionId, questionOptions);
        QuestionOption answer = questionOptions.stream()
                .filter(option -> option.getOptionKey().equals(correctOptionKey))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT));

        questionOptions.forEach(option -> option.applyApproval(option == answer));
        LocalDateTime approvedAt = LocalDateTime.now().withNano(0);
        question.approve(approvedAt);
        return new ApprovalResult(
                questionId, answer.getOptionKey(), question.getStatus(), approvedAt, editing.pendingQuestionIds(rows));
    }

    @Transactional
    public CompletionResult complete(Long memberId, Long reviewId) {
        var review = editing.lock(memberId, reviewId, ReviewStep.ANSWER_APPROVE);
        int approvedCount = approvalChecker.requireApproved(reviewId).size();
        review.moveTo(ReviewStep.PERSONA_SELECT);
        return new CompletionResult(reviewId, review.getCurrentStep(), approvedCount);
    }

    /**
     * 첫 실험 전 문항 승인·페르소나 선택 단계에서 검증 질문 선택으로 돌아간다. 이미 승인한 문항의 정답은 그대로 두어
     * 다시 선택해도 승인이 유지된다(Question.select 는 APPROVED 를 바꾸지 않는다). 첫 실험이 시작된 뒤에는 잠긴다.
     */
    @Transactional
    public BackResult back(Long memberId, Long reviewId) {
        var review = editing.lock(memberId, reviewId, ReviewStep.ANSWER_APPROVE, ReviewStep.PERSONA_SELECT);
        review.moveTo(ReviewStep.QUESTION_SELECT);
        return new BackResult(reviewId, review.getCurrentStep());
    }

    public record BackResult(Long reviewId, ReviewStep currentStep) {}

    public record CompletionResult(Long reviewId, ReviewStep currentStep, int approvedCount) {}

    public record ApprovalResult(
            Long questionId,
            String correctOptionKey,
            QuestionStatus status,
            LocalDateTime approvedAt,
            List<Long> pendingQuestionIds) {}
}
