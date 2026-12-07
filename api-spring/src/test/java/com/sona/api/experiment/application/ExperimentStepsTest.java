package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.Document;
import com.sona.api.experiment.application.ExperimentSteps.GradedAnswer;
import com.sona.api.experiment.application.ExperimentSteps.PartMemo;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.experiment.domain.ReadingMemo;
import com.sona.api.experiment.domain.ReadingMemoPart;
import com.sona.api.experiment.domain.ReadingMemoPartRepository;
import com.sona.api.experiment.domain.ReadingMemoRepository;
import com.sona.api.persona.ai.PersonaAi.GeneratedOptions;
import com.sona.api.persona.ai.PersonaAi.WrongOption;
import com.sona.api.persona.domain.ReviewPersona;
import com.sona.api.persona.domain.ReviewPersonaRepository;
import com.sona.api.persona.engine.ReadResult;
import com.sona.api.question.application.QuestionApprovalChecker;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewStep;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ExperimentStepsTest {
    private static final UUID ATTEMPT = UUID.fromString("972f72c1-860e-41d3-a710-ac6b2a201122");
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final ExperimentResponseRepository responses = mock(ExperimentResponseRepository.class);
    private final ReadingMemoRepository memos = mock(ReadingMemoRepository.class);
    private final ReadingMemoPartRepository parts = mock(ReadingMemoPartRepository.class);
    private final ReviewPersonaRepository personas = mock(ReviewPersonaRepository.class);
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
    private final QuestionApprovalChecker approval = mock(QuestionApprovalChecker.class);
    private final GuideTextReader guides = mock(GuideTextReader.class);
    private final ExperimentRuns runs = mock(ExperimentRuns.class);
    private final ExperimentSteps steps = new ExperimentSteps(
            experiments, responses, memos, parts, personas, questions, options, approval, guides, runs);

    @Test
    void rerunUsesOriginalDocumentLengthAndApprovedQuestions() {
        var original = experiment(10L, true);
        var rerun = experiment(20L, false);
        when(rerun.getParentExperiment()).thenReturn(original);
        guide(10L, 1L, "Wait 90 days.");
        guide(20L, 2L, "Wait 90 days before claiming benefits.");
        var question = mock(Question.class);
        when(question.getId()).thenReturn(30L);
        when(question.getQuestionText()).thenReturn("When can I claim?");
        when(approval.requireApproved(3L)).thenReturn(List.of(question));

        var plan = steps.prepare(20L);

        assertThat(plan.rootExperimentId()).isEqualTo(10L);
        assertThat(plan.guideDocumentId()).isEqualTo(2L);
        assertThat(plan.memoDocChars()).isEqualTo("Wait 90 days.".length());
        assertThat(plan.guideText()).isEqualTo("Wait 90 days before claiming benefits.");
        assertThat(plan.questions())
                .extracting(RunPlan.QuestionSnapshot::questionId)
                .containsExactly(30L);
    }

    @Test
    void rejectsBlankGuideBeforeCheckingQuestions() {
        experiment(10L, true);
        guide(10L, 1L, "  ");
        assertThatThrownBy(() -> steps.prepare(10L)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(approval, personas);
    }

    @Test
    void savesThreeOptionsAndOnlyPhrasesFoundInTheGuide() {
        var question = Question.builder().questionText("When can I claim?").build();
        when(questions.findById(30L)).thenReturn(Optional.of(question));
        var generated = new GeneratedOptions(
                30L,
                "After 90 days",
                List.of(new WrongOption("Immediately", true), new WrongOption("After one year", false)),
                List.of("90 days", "not present", ""));

        steps.saveOptions(List.of(generated), "Coverage starts after 90 days.");

        var captured = ArgumentCaptor.forClass(QuestionOption.class);
        verify(options, times(3)).save(captured.capture());
        assertThat(captured.getAllValues())
                .extracting(QuestionOption::getOptionKey)
                .containsExactly("A", "B", "C");
        assertThat(captured.getAllValues())
                .filteredOn(QuestionOption::isCorrect)
                .extracting(QuestionOption::getOptionText)
                .containsExactly("After 90 days");
        assertThat(captured.getAllValues())
                .filteredOn(QuestionOption::isCritical)
                .extracting(QuestionOption::getOptionText)
                .containsExactly("Immediately");
        assertThat(question.getKeyPhrases()).isEqualTo("90 days");
    }

    @Test
    void incompleteGeneratedOptionsDoNotWriteAnything() {
        var generated =
                new GeneratedOptions(30L, "After 90 days", List.of(new WrongOption("Immediately", true)), List.of());
        assertThatThrownBy(() -> steps.saveOptions(List.of(generated), "90 days"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("questionId=30");
        verifyNoInteractions(questions, options);
    }

    @Test
    void activeLeaseSavesMemoPartsAndGradedAnswersTogether() {
        var experiment = experiment(10L, true);
        var guide = mock(Document.class);
        var persona = mock(ReviewPersona.class);
        var question = mock(Question.class);
        when(runs.holds(10L, ATTEMPT)).thenReturn(true);
        when(experiments.getReferenceById(10L)).thenReturn(experiment);
        when(personas.getReferenceById(40L)).thenReturn(persona);
        when(questions.getReferenceById(30L)).thenReturn(question);
        when(guides.guideOf(10L)).thenReturn(Optional.of(guide));
        var read = new ReadResult("Wait 90 days", 2, 3, List.of("31"), 0, List.of("exclusion"), 20, List.of("30"));
        var answer = new GradedAnswer(30L, "A", "I read the wait period", GradingResult.CORRECT, true, List.of(1));

        steps.saveResult(
                10L,
                ATTEMPT,
                40L,
                "Wait 90 days",
                "Clear",
                read,
                List.of(answer),
                List.of(new PartMemo("Wait 90 days", 20, List.of("90 days"), "Clear")));

        var memo = ArgumentCaptor.forClass(ReadingMemo.class);
        verify(memos).save(memo.capture());
        assertThat(memo.getValue().getExperiment()).isSameAs(experiment);
        assertThat(memo.getValue().getMissedQuestionIds()).isEqualTo("31");
        assertThat(memo.getValue().getMemoBudget()).isEqualTo(20);
        var part = ArgumentCaptor.forClass(ReadingMemoPart.class);
        verify(parts).save(part.capture());
        assertThat(part.getValue().lines()).containsExactly("90 days");
        var row = ArgumentCaptor.forClass(ExperimentResponse.class);
        verify(responses).save(row.capture());
        assertThat(row.getValue().getQuestion()).isSameAs(question);
        assertThat(row.getValue().getDocument()).isSameAs(guide);
        assertThat(row.getValue().getGradingResult()).isEqualTo(GradingResult.CORRECT);
        assertThat(row.getValue().memoLineNumbers()).containsExactly(1);
    }

    @Test
    void staleLeaseCannotWriteOrCompleteAnExperiment() {
        assertThatThrownBy(() -> steps.saveResult(10L, ATTEMPT, 40L, "", "", null, List.of()))
                .isInstanceOf(ExperimentLeaseLostException.class);
        assertThatThrownBy(() -> steps.complete(10L, ATTEMPT)).isInstanceOf(ExperimentLeaseLostException.class);
        assertThat(steps.failRun(10L, ATTEMPT)).isFalse();
        verifyNoInteractions(experiments, responses, memos, parts);
    }

    @Test
    void claimingAndFailingRerunClearsPartialDataAndRestoresUploadStep() {
        var rerun = experiment(20L, false);
        when(runs.claimRun(20L, ATTEMPT, "worker")).thenReturn(true);
        when(runs.holds(20L, ATTEMPT)).thenReturn(true);

        assertThat(steps.claimForRun(20L, ATTEMPT, "worker")).isTrue();
        assertThat(steps.failRun(20L, ATTEMPT)).isTrue();
        verify(responses, times(2)).deleteByExperimentId(20L);
        verify(memos, times(2)).deleteByExperimentId(20L);
        verify(parts, times(2)).deleteByExperimentId(20L);
        verify(runs).clearLease(20L);
        verify(rerun).fail();
        verify(rerun.getReview()).moveTo(ReviewStep.REUPLOAD);
    }

    @Test
    void duplicateClaimPreservesPartialDataForCurrentOwner() {
        assertThat(steps.claimForRun(20L, ATTEMPT, "worker")).isFalse();
        verifyNoInteractions(responses, memos, parts);
    }

    @Test
    void completingWithLeaseMovesReviewToReport() {
        var experiment = experiment(10L, true);
        when(runs.holds(10L, ATTEMPT)).thenReturn(true);

        steps.complete(10L, ATTEMPT);

        verify(runs).clearLease(10L);
        verify(experiment).complete();
        verify(experiment.getReview()).moveTo(ReviewStep.REPORT);
        verify(experiment.getReview()).complete();
    }

    private Experiment experiment(Long id, boolean initial) {
        var experiment = mock(Experiment.class);
        var review = mock(Review.class);
        when(experiment.getReview()).thenReturn(review);
        when(review.getId()).thenReturn(3L);
        when(experiment.getId()).thenReturn(id);
        when(experiment.isInitial()).thenReturn(initial);
        when(experiment.getStatus()).thenReturn(ExperimentStatus.RUNNING);
        when(experiments.findById(id)).thenReturn(Optional.of(experiment));
        return experiment;
    }

    private void guide(Long experimentId, Long guideId, String text) {
        var guide = mock(Document.class);
        when(guide.getId()).thenReturn(guideId);
        when(guides.guideOf(experimentId)).thenReturn(Optional.of(guide));
        when(guides.textOf(guide)).thenReturn(text);
    }
}
