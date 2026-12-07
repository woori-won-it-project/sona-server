package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.Document;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.review.domain.Review;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ExperimentComparisonServiceTest {
    private final ReviewFinder reviews = mock(ReviewFinder.class);
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final ExperimentResponseRepository responses = mock(ExperimentResponseRepository.class);
    private final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
    private final RevisionSuggestionRepository suggestions = mock(RevisionSuggestionRepository.class);
    private final GuideTextReader guides = mock(GuideTextReader.class);
    private final ExperimentComparisonService service =
            new ExperimentComparisonService(reviews, experiments, responses, options, suggestions, guides);

    @Test
    void comparisonUsesDocumentQuotesAndCountsCriticalAnswersSeparately() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.COMPLETED);
        var question = mock(Question.class);
        when(question.getId()).thenReturn(30L);
        when(question.getQuestionText()).thenReturn("When is the benefit payable?");
        String before = "A benefit is paid after 90 days.";
        String after = "Wait 90 days before claiming the benefit.";
        guide(10L, 1L, before);
        guide(20L, 2L, after);
        var suggestion = mock(RevisionSuggestion.class);
        when(suggestion.getQuestion()).thenReturn(question);
        when(suggestion.getOriginalText()).thenReturn(before);
        when(suggestion.getSuggestedText()).thenReturn(after);
        when(suggestion.getSourcePage()).thenReturn(4);
        when(suggestions.findByExperimentId(10L)).thenReturn(List.of(suggestion));
        var critical = QuestionOption.builder()
                .question(question)
                .optionKey("C")
                .optionText("Immediately")
                .critical(true)
                .build();
        var correct = QuestionOption.builder()
                .question(question)
                .optionKey("A")
                .optionText("After 90 days")
                .correct(true)
                .build();
        when(options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(List.of(30L)))
                .thenReturn(List.of(correct, critical));
        var right = response(question, GradingResult.CORRECT, "A");
        var beforeResponses = List.of(
                right,
                response(question, GradingResult.INCORRECT, "B"),
                response(question, GradingResult.INCORRECT, "C"),
                response(question, GradingResult.UNDETERMINED, null));
        when(responses.findByExperimentId(10L)).thenReturn(beforeResponses);
        when(responses.findByExperimentId(20L)).thenReturn(List.of(right));

        var result = service.compare(7L, 3L, 10L, 20L);

        assertThat(result.baseline().responseCount()).isEqualTo(4);
        assertThat(result.baseline().incorrectCount()).isEqualTo(1);
        assertThat(result.baseline().criticalCount()).isEqualTo(1);
        assertThat(result.baseline().undeterminedCount()).isEqualTo(1);
        assertThat(result.baseline().rates().criticalCount()).isEqualTo(25.0);
        assertThat(result.target().documentVersion()).isEqualTo(2L);
        assertThat(result.target().rates().correctCount()).isEqualTo(100.0);
        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.questionId()).isEqualTo(30L);
            assertThat(row.before()).isEqualTo(before);
            assertThat(row.after()).isEqualTo(after);
            assertThat(row.page()).isEqualTo(4);
            assertThat(row.result().before()).isEqualTo(75.0);
            assertThat(row.result().after()).isZero();
        });
        verify(reviews).getOwned(7L, 3L);
    }

    @Test
    void rejectsSameExperimentBeforeLoadingData() {
        assertError(10L, 10L, ErrorCode.INVALID_INPUT);
        verifyNoInteractions(experiments, responses, guides);
    }

    @Test
    void rejectsExperimentFromAnotherReview() {
        experiment(10L, 4L, 1, ExperimentStatus.COMPLETED);
        assertError(10L, 20L, ErrorCode.NOT_FOUND);
        verifyNoInteractions(responses, guides);
    }

    @Test
    void rejectsUnfinishedTarget() {
        experiment(10L, 3L, 1, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 2, ExperimentStatus.RUNNING);
        assertError(10L, 20L, ErrorCode.COMPARISON_NOT_AVAILABLE);
        verifyNoInteractions(responses, guides);
    }

    @Test
    void rejectsReverseRoundOrder() {
        experiment(10L, 3L, 2, ExperimentStatus.COMPLETED);
        experiment(20L, 3L, 1, ExperimentStatus.COMPLETED);
        assertError(10L, 20L, ErrorCode.INVALID_INPUT);
        verifyNoInteractions(responses, guides);
    }

    private void assertError(Long baseline, Long target, ErrorCode code) {
        assertThatThrownBy(() -> service.compare(7L, 3L, baseline, target))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }

    private void experiment(Long id, Long reviewId, int round, ExperimentStatus status) {
        var experiment = mock(Experiment.class);
        var review = mock(Review.class);
        when(review.getId()).thenReturn(reviewId);
        when(experiment.getReview()).thenReturn(review);
        when(experiment.getId()).thenReturn(id);
        when(experiment.getRoundNumber()).thenReturn(round);
        when(experiment.getStatus()).thenReturn(status);
        when(experiments.findById(id)).thenReturn(Optional.of(experiment));
    }

    private void guide(Long experimentId, Long version, String text) {
        var guide = mock(Document.class);
        when(guide.getVersion()).thenReturn(version);
        when(guides.guideOf(experimentId)).thenReturn(Optional.of(guide));
        when(guides.textOf(guide)).thenReturn(text);
    }

    private ExperimentResponse response(Question question, GradingResult grade, String selected) {
        var response = mock(ExperimentResponse.class);
        when(response.getQuestion()).thenReturn(question);
        when(response.getGradingResult()).thenReturn(grade);
        when(response.getSelectedOption()).thenReturn(selected);
        return response;
    }
}
