package com.sona.api.question.application;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.question.domain.QuestionStatus;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewStep;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class QuestionSelectionService {

    private final QuestionReviewEditing editing;
    private final QuestionRepository questions;
    private final QuestionOptionRepository options;

    @Transactional
    public SelectionResult select(Long memberId, Long reviewId, List<Long> questionIds) {
        if (questionIds == null || questionIds.isEmpty() || questionIds.stream().anyMatch(Objects::isNull)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        Set<Long> selected = new HashSet<>(questionIds);
        if (selected.size() != questionIds.size()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        Review review = editing.lock(memberId, reviewId, ReviewStep.QUESTION_SELECT);
        List<Question> rows = questions.findByReviewIdOrderByIdAsc(reviewId);
        Set<Long> reviewQuestionIds = rows.stream().map(Question::getId).collect(Collectors.toSet());
        for (Long questionId : questionIds) {
            if (!reviewQuestionIds.contains(questionId)) {
                if (questions.findOwnedReviewId(memberId, questionId).isEmpty()) {
                    throw new BusinessException(ErrorCode.NOT_FOUND);
                }
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
        }

        var optionsByQuestion = options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(selected).stream()
                .collect(Collectors.groupingBy(option -> option.getQuestion().getId()));
        for (Long questionId : questionIds) {
            editing.validateOptions(questionId, optionsByQuestion.getOrDefault(questionId, List.of()));
        }
        for (Question question : rows) {
            if (selected.contains(question.getId())) {
                question.select();
            } else if (question.getStatus() != QuestionStatus.DRAFT) {
                question.deselect();
            }
        }
        review.moveTo(ReviewStep.ANSWER_APPROVE);
        return new SelectionResult(
                reviewId, review.getCurrentStep(), selected.size(), editing.pendingQuestionIds(rows));
    }

    public record SelectionResult(
            Long reviewId, ReviewStep currentStep, int selectedCount, List<Long> pendingQuestionIds) {}
}
