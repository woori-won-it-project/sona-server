package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.Document;
import com.sona.api.experiment.api.ExperimentReportResponse;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.experiment.domain.ReadingMemo;
import com.sona.api.experiment.domain.ReadingMemoRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.member.domain.Member;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.domain.Persona;
import com.sona.api.persona.domain.ReviewPersona;
import com.sona.api.persona.domain.ReviewPersonaRepository;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.review.domain.Review;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ExperimentReportServiceTest {
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final ExperimentResponseRepository responses = mock(ExperimentResponseRepository.class);
    private final ReadingMemoRepository memos = mock(ReadingMemoRepository.class);
    private final ReviewPersonaRepository personas = mock(ReviewPersonaRepository.class);
    private final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
    private final GuideTextReader guides = mock(GuideTextReader.class);
    private final ExperimentReportService service =
            new ExperimentReportService(experiments, responses, memos, personas, options, guides);

    @Test
    void aggregatesAccuracyByLiteracyAndRetainsAnswerEvidence() {
        experiment(7L, ExperimentStatus.COMPLETED);
        var question = mock(Question.class);
        when(question.getId()).thenReturn(30L);
        when(question.getKeyPhrases()).thenReturn("after 90 days");
        var high = persona(40L, FinancialLiteracy.HIGH);
        var low = persona(41L, FinancialLiteracy.LOW);
        when(personas.findWithPersonaByReviewId(3L)).thenReturn(List.of(low, high));
        String sentence = "Coverage begins after 90 days.";
        var guide = mock(Document.class);
        when(guides.guideOf(10L)).thenReturn(Optional.of(guide));
        when(guides.textOf(guide)).thenReturn(sentence);
        var correct = QuestionOption.builder()
                .question(question)
                .optionKey("A")
                .optionText("After 90 days")
                .correct(true)
                .build();
        var critical = QuestionOption.builder()
                .question(question)
                .optionKey("C")
                .optionText("Immediately")
                .critical(true)
                .build();
        when(options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(List.of(30L)))
                .thenReturn(List.of(correct, critical));
        when(responses.findByExperimentId(10L))
                .thenReturn(List.of(
                        response(question, high, "A", GradingResult.CORRECT, true),
                        response(question, low, "C", GradingResult.INCORRECT, false)));
        var memo = mock(ReadingMemo.class);
        when(memo.getReviewPersona()).thenReturn(high);
        when(memo.getMemo()).thenReturn(sentence);
        when(memo.getMaskedTerms()).thenReturn("deductible\nexclusion");
        when(memo.getMissedQuestionIds()).thenReturn("31, invalid, 32");
        when(memos.findByExperimentId(10L)).thenReturn(List.of(memo));

        var report = service.report(7L, 10L);

        assertThat(report.summary()).isEqualTo(new ExperimentReportResponse.Summary(2, 1, 50.0, 0, 1));
        assertThat(report.questions()).singleElement().satisfies(item -> {
            assertThat(item.accuracyByLiteracy())
                    .isEqualTo(Map.of(FinancialLiteracy.HIGH, 100.0, FinancialLiteracy.LOW, 0.0));
            assertThat(item.evidence().text()).isEqualTo(sentence);
            assertThat(item.evidence().readCount()).isEqualTo(1);
            assertThat(item.causes().notSeen()).isEqualTo(1);
            assertThat(item.criticalCount()).isEqualTo(1);
            assertThat(item.options())
                    .extracting(ExperimentReportResponse.OptionCount::count)
                    .containsExactly(1, 1);
        });
        assertThat(report.personas())
                .extracting(ExperimentReportResponse.PersonaReport::reviewPersonaId)
                .containsExactly(40L, 41L);
        assertThat(report.personas().getFirst()).satisfies(person -> {
            assertThat(person.memo().text()).isEqualTo(sentence);
            assertThat(person.missedQuestionIds()).containsExactly(31L, 32L);
            assertThat(person.maskedTerms()).containsExactly("deductible", "exclusion");
            assertThat(person.answers().getFirst().memoLines()).containsExactly(1);
        });
        assertThat(report.personas().getLast().answers().getFirst().critical()).isTrue();
    }

    @Test
    void emptyCompletedExperimentReturnsZeroSummary() {
        experiment(7L, ExperimentStatus.COMPLETED);
        var report = service.report(7L, 10L);
        assertThat(report.summary()).isEqualTo(new ExperimentReportResponse.Summary(0, 0, 0.0, 0, 0));
        assertThat(report.questions()).isEmpty();
        assertThat(report.personas()).isEmpty();
    }

    @Test
    void unfinishedExperimentCannotBeReported() {
        experiment(7L, ExperimentStatus.RUNNING);
        assertError(ErrorCode.REPORT_NOT_READY);
        verifyNoInteractions(responses, memos, guides);
    }

    @Test
    void experimentOwnedByAnotherMemberIsNotFound() {
        experiment(8L, ExperimentStatus.COMPLETED);
        assertError(ErrorCode.NOT_FOUND);
        verifyNoInteractions(responses, memos, guides);
    }

    private void assertError(ErrorCode code) {
        assertThatThrownBy(() -> service.report(7L, 10L))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }

    private void experiment(Long ownerId, ExperimentStatus status) {
        var experiment = mock(Experiment.class);
        var review = mock(Review.class);
        var owner = mock(Member.class);
        when(owner.getId()).thenReturn(ownerId);
        when(review.getMember()).thenReturn(owner);
        when(review.getId()).thenReturn(3L);
        when(experiment.getReview()).thenReturn(review);
        when(experiment.getId()).thenReturn(10L);
        when(experiment.getStatus()).thenReturn(status);
        when(experiments.findById(10L)).thenReturn(Optional.of(experiment));
    }

    private ReviewPersona persona(Long id, FinancialLiteracy literacy) {
        var reviewPersona = mock(ReviewPersona.class);
        var persona = mock(Persona.class);
        when(reviewPersona.getId()).thenReturn(id);
        when(reviewPersona.getPersona()).thenReturn(persona);
        when(persona.getFinancialLiteracy()).thenReturn(literacy);
        return reviewPersona;
    }

    private ExperimentResponse response(
            Question question, ReviewPersona persona, String option, GradingResult grade, boolean seen) {
        return ExperimentResponse.builder()
                .question(question)
                .reviewPersona(persona)
                .selectedOption(option)
                .gradingResult(grade)
                .evidenceSeen(seen)
                .memoLines(seen ? List.of(1) : List.of())
                .build();
    }
}
