package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.experiment.api.ExperimentReportResponse;
import com.sona.api.experiment.api.ExperimentReportResponse.Causes;
import com.sona.api.experiment.api.ExperimentReportResponse.OptionCount;
import com.sona.api.experiment.api.ExperimentReportResponse.QuestionReport;
import com.sona.api.experiment.api.ExperimentReportResponse.Summary;
import com.sona.api.experiment.application.ExperimentReportService;
import com.sona.api.experiment.application.GuideTextReader;
import com.sona.api.experiment.application.ReportCalculator.Level;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionEvidence;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.revision.ai.RevisionAi;
import com.sona.api.revision.ai.RevisionAi.Draft;
import com.sona.api.revision.api.RevisionBulkRequest;
import com.sona.api.revision.api.RevisionBulkResponse.Outcome;
import com.sona.api.revision.domain.ChangeType;
import com.sona.api.revision.domain.RevisionJobState;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class RevisionSuggestionServiceTest {
    private static final String ORIGINAL = "Coverage begins after 90 days.";
    private static final String REVISED = "Wait until after 90 days to claim coverage.";
    private final ExperimentReportService reports = mock(ExperimentReportService.class);
    private final GuideTextReader guides = mock(GuideTextReader.class);
    private final ClauseRepository clauses = mock(ClauseRepository.class);
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final QuestionEvidenceRepository evidence = mock(QuestionEvidenceRepository.class);
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final RevisionSuggestionRepository suggestions = mock(RevisionSuggestionRepository.class);
    private final RevisionAi ai = mock(RevisionAi.class);
    private final RevisionJobs jobs = mock(RevisionJobs.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final TransactionTemplate transaction = new TransactionTemplate(mock(PlatformTransactionManager.class));
    private final RevisionSuggestionService service = new RevisionSuggestionService(
            reports, guides, clauses, questions, evidence, experiments, suggestions, ai, transaction, jobs, events);

    @Test
    void generatesFromSavedGuideQuoteAndPersistsValidatedDraft() {
        var guide = setupReport();
        var question =
                Question.builder().questionText("When does coverage begin?").build();
        question.assignKeyPhrases("after 90 days");
        when(questions.findById(30L)).thenReturn(Optional.of(question));
        when(questions.getReferenceById(30L)).thenReturn(question);
        var experiment = mock(Experiment.class);
        when(experiments.getReferenceById(10L)).thenReturn(experiment);
        quote();
        when(ai.suggest(any(), anyList()))
                .thenReturn(
                        new Draft("Coverage begins after 30 days.", ChangeType.REWORD, "Wrong duration", null),
                        new Draft(
                                REVISED, ChangeType.REWORD, "Moves timing first", List.of("Clarifies waiting period")));

        var generated = service.generate(job());
        service.save(job(), generated);

        assertThat(generated.originalText()).isEqualTo(ORIGINAL);
        assertThat(generated.revised()).isEqualTo(REVISED);
        assertThat(generated.page()).isEqualTo(8);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> feedback = ArgumentCaptor.forClass(List.class);
        verify(ai, times(2)).suggest(any(), feedback.capture());
        assertThat(feedback.getAllValues().getFirst()).isEmpty();
        assertThat(feedback.getAllValues().getLast()).isNotEmpty();
        var saved = ArgumentCaptor.forClass(RevisionSuggestion.class);
        verify(suggestions).save(saved.capture());
        assertThat(saved.getValue().getDocument()).isSameAs(guide);
        assertThat(saved.getValue().getQuestion()).isSameAs(question);
        assertThat(saved.getValue().getExperiment()).isSameAs(experiment);
        assertThat(saved.getValue().getChangeNotes()).isEqualTo("Clarifies waiting period");
    }

    @Test
    void rejectsDraftAfterThreeFailedValidations() {
        setupReport();
        quote();
        when(ai.suggest(any(), anyList())).thenReturn(new Draft(" ", ChangeType.REWORD, "Empty draft", null));

        assertThatThrownBy(() -> service.generate(job()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.REVISION_GENERATION_FAILED));
        verify(ai, times(3)).suggest(any(), anyList());
        verifyNoInteractions(suggestions);
    }

    @Test
    void replacesExistingSuggestionAndExposesSavedNotesInDetail() {
        var guide = setupReport();
        quote();
        var previous = RevisionSuggestion.builder()
                .document(guide)
                .sourcePage(1)
                .originalText(ORIGINAL)
                .suggestedText("Old draft")
                .changeType(ChangeType.REWORD)
                .build();
        when(suggestions.findByExperimentIdAndQuestionId(10L, 30L)).thenReturn(Optional.of(previous));
        var id = UUID.randomUUID();
        when(jobs.status(10L, 30L))
                .thenReturn(Optional.of(new RevisionJobs.Status(id, RevisionJobState.PENDING, null)));

        service.save(
                job(),
                new RevisionSuggestionService.Generated(
                        guide,
                        8,
                        3,
                        ORIGINAL,
                        REVISED,
                        "Clarifies timing",
                        ChangeType.SPLIT,
                        "First note\nSecond note"));

        var detail = service.detail(7L, 10L, 30L);
        assertThat(detail.source().text()).isEqualTo(ORIGINAL);
        assertThat(detail.suggestion().text()).isEqualTo(REVISED);
        assertThat(detail.suggestion().changes()).containsExactly("First note", "Second note");
        assertThat(detail.generation().jobId()).isEqualTo(id);
        verify(suggestions).save(previous);
        verifyNoInteractions(experiments);
    }

    @Test
    void bulkReportsAcceptedAndUnknownQuestionsAndPublishesOnlyAcceptedJob() {
        setupReport();
        quote();
        when(jobs.lockQuestion(30L)).thenReturn(true);
        var request = new RevisionBulkRequest(List.of(
                new RevisionBulkRequest.Item(30L, null),
                new RevisionBulkRequest.Item(30L, null),
                new RevisionBulkRequest.Item(99L, null)));

        var result = service.submitBulk(7L, 10L, request);

        assertThat(result.items()).extracting(item -> item.outcome()).containsExactly(Outcome.ACCEPTED, Outcome.ERROR);
        assertThat(result.items().getLast().errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        verify(jobs).insert(eq(result.items().getFirst().jobId()), eq(10L), eq(30L), eq(7L));
        verify(events).publishEvent(any(RevisionJobRequested.class));
    }

    @Test
    void sourceUnavailablePreventsSingleJobSubmission() {
        setupReport();
        assertThatThrownBy(() -> service.submit(7L, 10L, 30L))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.REVISION_SOURCE_UNAVAILABLE));
        verifyNoInteractions(jobs, events, ai);
    }

    @Test
    void detailAndAiInputNameTheMostPickedWrongOption() {
        setupReport(List.of(
                new OptionCount("A", "After 90 days", true, false, 1),
                new OptionCount("B", "Right away", false, true, 2),
                new OptionCount("C", "After 30 days", false, false, 1)));
        when(jobs.status(10L, 30L)).thenReturn(Optional.empty());

        var detail = service.detail(7L, 10L, 30L);

        assertThat(detail.misread().option()).isEqualTo("Right away");
        assertThat(detail.misread().count()).isEqualTo(2);
        var report = reports.report(7L, 10L).questions().get(0);
        assertThat(RevisionSuggestionService.misreads(report)).contains("가장 많이 고른 오답: Right away (2명)");
    }

    @Test
    void noWrongPickMeansNoMisread() {
        setupReport(List.of(new OptionCount("A", "After 90 days", true, false, 4)));
        when(jobs.status(10L, 30L)).thenReturn(Optional.empty());

        assertThat(service.detail(7L, 10L, 30L).misread()).isNull();
    }

    private Document setupReport() {
        return setupReport(List.of());
    }

    private Document setupReport(List<OptionCount> options) {
        var question = new QuestionReport(
                30L,
                1,
                "Waiting period",
                "When does coverage begin?",
                "After 90 days",
                null,
                Level.RISK,
                25,
                1,
                1,
                2,
                0,
                options,
                Map.of(FinancialLiteracy.LOW, 25.0),
                new Causes(2, 1, 0, 0),
                null);
        when(reports.report(7L, 10L))
                .thenReturn(new ExperimentReportResponse(
                        10L, 3L, 1, null, new Summary(4, 1, 25, 1, 2), List.of(question), List.of()));
        var guide = mock(Document.class);
        when(guide.getId()).thenReturn(5L);
        when(guide.getVersion()).thenReturn(1L);
        when(guide.getOriginalFilename()).thenReturn("guide.pdf");
        when(guides.guideOf(10L)).thenReturn(Optional.of(guide));
        when(guides.textOf(guide)).thenReturn(ORIGINAL);
        return guide;
    }

    private void quote() {
        var quote = QuestionEvidence.builder()
                .evidenceText(RevisionSuggestionService.GUIDE_EVIDENCE_PREFIX + "\n" + ORIGINAL)
                .sourcePage(8)
                .build();
        when(evidence.findByQuestionIdIn(List.of(30L))).thenReturn(List.of(quote));
    }

    private RevisionJobs.Job job() {
        return new RevisionJobs.Job(UUID.randomUUID(), 10L, 30L, 7L, UUID.randomUUID(), 1);
    }
}
