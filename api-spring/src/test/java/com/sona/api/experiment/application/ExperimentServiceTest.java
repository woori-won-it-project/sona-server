package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.api.StartExperimentRequest;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentDocument;
import com.sona.api.experiment.domain.ExperimentDocumentRepository;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.ExperimentType;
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
import com.sona.api.question.application.QuestionApprovalChecker;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.question.domain.QuestionStatus;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewStep;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

class ExperimentServiceTest {
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final ExperimentDocumentRepository experimentDocuments = mock(ExperimentDocumentRepository.class);
    private final ExperimentResponseRepository responses = mock(ExperimentResponseRepository.class);
    private final ReadingMemoRepository memos = mock(ReadingMemoRepository.class);
    private final ReviewPersonaRepository personas = mock(ReviewPersonaRepository.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final QuestionApprovalChecker approval = mock(QuestionApprovalChecker.class);
    private final ReviewFinder reviews = mock(ReviewFinder.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ClauseRepository clauses = mock(ClauseRepository.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<DocumentStorage> storages = mock(ObjectProvider.class);

    private final ExperimentService service = new ExperimentService(
            experiments,
            experimentDocuments,
            responses,
            memos,
            personas,
            documents,
            options,
            questions,
            approval,
            reviews,
            events,
            clauses,
            storages);

    @Test
    void startsInitialExperimentWithGuideAndTermsAndPublishesItsId() {
        var review = Review.builder().title("Insurance review").build();
        when(reviews.lockOwned(7L, 3L)).thenReturn(review);
        var guide = readyToStart(1L);
        var terms = mock(Document.class);
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(3L, DocumentType.TERMS))
                .thenReturn(Optional.of(terms));
        when(storages.getIfAvailable()).thenReturn(mock(DocumentStorage.class));
        when(experiments.save(any(Experiment.class))).thenAnswer(call -> {
            var experiment = call.<Experiment>getArgument(0);
            ReflectionTestUtils.setField(experiment, "id", 10L);
            return experiment;
        });

        var result = service.start(7L, 3L, new StartExperimentRequest(ExperimentType.INITIAL, null));

        assertThat(result.experimentId()).isEqualTo(10L);
        assertThat(result.roundNumber()).isEqualTo(1);
        assertThat(result.status()).isEqualTo(ExperimentStatus.RUNNING);
        assertThat(review.getCurrentStep()).isEqualTo(ReviewStep.EXPERIMENT);
        var snapshots = ArgumentCaptor.forClass(ExperimentDocument.class);
        verify(experimentDocuments, times(2)).save(snapshots.capture());
        assertThat(snapshots.getAllValues())
                .extracting(ExperimentDocument::getDocument)
                .containsExactly(guide, terms);
        verify(events).publishEvent(new ExperimentStartedEvent(10L));
    }

    @Test
    void rejectsRerunWithoutNewGuideVersion() {
        var guide = readyToStart(2L);
        var parent = experiment(10L, 7L);
        when(parent.getStatus()).thenReturn(ExperimentStatus.COMPLETED);
        when(experiments.findTopByReviewIdAndStatusOrderByRoundNumberDesc(3L, ExperimentStatus.COMPLETED))
                .thenReturn(Optional.of(parent));
        when(experimentDocuments.findByExperimentId(10L))
                .thenReturn(List.of(ExperimentDocument.builder()
                        .experiment(parent)
                        .document(guide)
                        .build()));

        assertStartError(new StartExperimentRequest(ExperimentType.RERUN, 10L), ErrorCode.NEW_DOCUMENT_REQUIRED);
        verifyNoInteractions(events, storages);
    }

    /** V2 까지 끝났어도 V1 을 기준으로 재실험할 수 있다. 회차는 가장 최근 완료 회차 다음 (이슈 #213) */
    @Test
    void rerunsFromOlderCompletedExperiment() {
        when(reviews.lockOwned(7L, 3L))
                .thenReturn(Review.builder().title("Insurance review").build());
        readyToStart(3L);
        var first = experiment(10L, 7L);
        when(first.getStatus()).thenReturn(ExperimentStatus.COMPLETED);
        when(first.getRoundNumber()).thenReturn(1);
        var latest = experiment(11L, 7L);
        when(latest.getRoundNumber()).thenReturn(2);
        when(experiments.findTopByReviewIdAndStatusOrderByRoundNumberDesc(3L, ExperimentStatus.COMPLETED))
                .thenReturn(Optional.of(latest));
        var v1 = mock(Document.class);
        when(v1.getVersion()).thenReturn(1L);
        when(v1.getDocumentType()).thenReturn(DocumentType.PRODUCT_GUIDE);
        when(experimentDocuments.findByExperimentId(10L))
                .thenReturn(List.of(ExperimentDocument.builder()
                        .experiment(first)
                        .document(v1)
                        .build()));
        when(storages.getIfAvailable()).thenReturn(mock(DocumentStorage.class));
        when(experiments.save(any(Experiment.class))).thenAnswer(call -> {
            var experiment = call.<Experiment>getArgument(0);
            ReflectionTestUtils.setField(experiment, "id", 12L);
            return experiment;
        });

        var result = service.start(7L, 3L, new StartExperimentRequest(ExperimentType.RERUN, 10L));

        assertThat(result.roundNumber()).isEqualTo(3);
        var saved = ArgumentCaptor.forClass(Experiment.class);
        verify(experiments).save(saved.capture());
        assertThat(saved.getValue().getParentExperiment()).isSameAs(first);
    }

    @Test
    void rejectsRerunFromUnfinishedExperiment() {
        readyToStart(3L);
        var failed = experiment(10L, 7L);
        when(failed.getStatus()).thenReturn(ExperimentStatus.FAILED);

        assertStartError(new StartExperimentRequest(ExperimentType.RERUN, 10L), ErrorCode.INVALID_PARENT_EXPERIMENT);
    }

    @Test
    void rejectsMismatchedTypeBeforeAccessingExperimentData() {
        assertStartError(new StartExperimentRequest(ExperimentType.INITIAL, 10L), ErrorCode.INVALID_INPUT);
        verifyNoInteractions(experiments, documents, events);
    }

    @Test
    void runningExperimentBlocksAnotherStart() {
        when(experiments.existsByReviewIdAndStatus(3L, ExperimentStatus.RUNNING))
                .thenReturn(true);
        assertStartError(new StartExperimentRequest(ExperimentType.INITIAL, null), ErrorCode.REVIEW_PROCESSING);
        verifyNoInteractions(approval, documents, events);
    }

    @Test
    void statusUsesSortedPanelAndApprovedQuestionCount() {
        experiment(10L, 7L);
        var first = persona(40L, 5L);
        var second = persona(41L, 4L);
        when(personas.findByReviewId(3L)).thenReturn(List.of(first, second));
        when(questions.findByReviewIdAndStatusOrderByIdAsc(3L, QuestionStatus.APPROVED))
                .thenReturn(List.of(mock(Question.class), mock(Question.class)));
        when(responses.countByExperimentId(10L)).thenReturn(2L);

        var status = service.status(7L, 10L);

        assertThat(status.experimentId()).isEqualTo(10L);
        assertThat(status.reviewId()).isEqualTo(3L);
        assertThat(status.personaIds()).containsExactly(4L, 5L);
        assertThat(status.completedResponses()).isEqualTo(2);
        assertThat(status.totalResponses()).isEqualTo(4);
    }

    @Test
    void responsesJoinMemoAndCriticalOptionAndKeepLegacyResponse() {
        var experiment = experiment(10L, 7L);
        var persona = persona(40L, 5L);
        var guide = mock(Document.class);
        when(guide.getId()).thenReturn(2L);
        var first = question(30L);
        var second = question(31L);
        var chosen = QuestionOption.builder()
                .question(first)
                .optionKey("C")
                .optionText("Immediately")
                .critical(true)
                .build();
        var wrong = ExperimentResponse.builder()
                .experiment(experiment)
                .reviewPersona(persona)
                .document(guide)
                .question(first)
                .selectedOption("C")
                .gradingResult(GradingResult.INCORRECT)
                .evidencePage(8)
                .evidenceText("Coverage after 90 days")
                .build();
        var legacy = ExperimentResponse.builder()
                .experiment(experiment)
                .reviewPersona(persona)
                .document(guide)
                .question(second)
                .gradingResult(GradingResult.UNDETERMINED)
                .build();
        when(responses.findByExperimentId(10L)).thenReturn(List.of(legacy, wrong));
        when(options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(List.of(31L, 30L)))
                .thenReturn(List.of(chosen));
        when(memos.findByExperimentId(10L))
                .thenReturn(List.of(ReadingMemo.builder()
                        .reviewPersona(persona)
                        .memo("Wait period")
                        .build()));

        assertThat(service.responses(7L, 10L)).singleElement().satisfies(result -> {
            assertThat(result.readingMemo()).isEqualTo("Wait period");
            assertThat(result.responses().getFirst().selectedOptionText()).isEqualTo("Immediately");
            assertThat(result.responses().getFirst().critical()).isTrue();
            assertThat(result.responses().getFirst().evidence().evidenceText()).isEqualTo("Coverage after 90 days");
            assertThat(result.responses().getLast().gradingResult()).isEqualTo(GradingResult.UNDETERMINED);
            assertThat(result.responses().getLast().selectedOptionText()).isNull();
        });
    }

    private void assertStartError(StartExperimentRequest request, ErrorCode expected) {
        assertThatThrownBy(() -> service.start(7L, 3L, request))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(expected));
    }

    private Document readyToStart(Long guideVersion) {
        var question = mock(Question.class);
        var persona = mock(ReviewPersona.class);
        when(approval.requireApproved(3L)).thenReturn(List.of(question));
        when(personas.findByReviewId(3L)).thenReturn(List.of(persona));
        var guide = mock(Document.class);
        when(guide.getVersion()).thenReturn(guideVersion);
        when(guide.getDocumentType()).thenReturn(DocumentType.PRODUCT_GUIDE);
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(3L, DocumentType.PRODUCT_GUIDE))
                .thenReturn(Optional.of(guide));
        return guide;
    }

    private Experiment experiment(Long id, Long memberId) {
        var experiment = mock(Experiment.class);
        var review = mock(Review.class);
        var member = mock(Member.class);
        when(experiment.getId()).thenReturn(id);
        when(experiment.getReview()).thenReturn(review);
        when(review.getId()).thenReturn(3L);
        when(review.getMember()).thenReturn(member);
        when(member.getId()).thenReturn(memberId);
        when(experiments.findById(id)).thenReturn(Optional.of(experiment));
        return experiment;
    }

    private ReviewPersona persona(Long rowId, Long personaId) {
        var row = mock(ReviewPersona.class);
        var persona = mock(Persona.class);
        when(row.getId()).thenReturn(rowId);
        when(row.getPersona()).thenReturn(persona);
        when(persona.getId()).thenReturn(personaId);
        when(persona.getFinancialLiteracy()).thenReturn(FinancialLiteracy.HIGH);
        return row;
    }

    private Question question(Long id) {
        var question = mock(Question.class);
        when(question.getId()).thenReturn(id);
        return question;
    }
}
