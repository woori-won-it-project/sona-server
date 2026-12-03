package com.sona.api.question.application;

import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionStatus;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class QuestionReviewEditing {

    private final ReviewRepository reviews;
    private final ExperimentRepository experiments;

    Review lock(Long memberId, Long reviewId, ReviewStep... steps) {
        // Share the review row lock with deletion and the manual-question writer.
        Review review = reviews.findOwnedForDeletion(memberId, reviewId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (review.isAnalyzing() || experiments.existsByReviewIdAndStatus(reviewId, ExperimentStatus.RUNNING)) {
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }
        if (experiments.existsByReviewIdAndStatusNot(reviewId, ExperimentStatus.FAILED)) {
            throw new BusinessException(ErrorCode.REVIEW_LOCKED);
        }
        if (review.getStatus() != ReviewStatus.IN_PROGRESS || !List.of(steps).contains(review.getCurrentStep())) {
            throw new BusinessException(ErrorCode.INVALID_REVIEW_STATUS);
        }
        return review;
    }

    void validateOptions(Long questionId, List<QuestionOption> options) {
        if (options.size() != 3
                || !options.stream()
                        .map(QuestionOption::getOptionKey)
                        .collect(Collectors.toSet())
                        .equals(Set.of("A", "B", "C"))
                || options.stream().filter(QuestionOption::isCorrect).count() != 1) {
            throw new BusinessException(ErrorCode.INVALID_QUESTION_STATUS, Map.of("questionId", questionId));
        }
    }

    List<Long> pendingQuestionIds(List<Question> questions) {
        return questions.stream()
                .filter(question -> question.getStatus() == QuestionStatus.SELECTED)
                .map(Question::getId)
                .toList();
    }
}
