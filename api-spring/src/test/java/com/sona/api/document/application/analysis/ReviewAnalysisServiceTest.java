package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentStorage.FailureReason;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.member.domain.MemberRepository;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.application.ReviewDeletionService;
import com.sona.api.review.application.ReviewQueryService;
import com.sona.api.review.domain.AnalysisPhase;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStep;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:h2:mem:sona-analysis;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")
@ActiveProfiles("mock")
@AutoConfigureMockMvc
class ReviewAnalysisServiceTest {
    @Autowired
    private MockMvc mvc;

    @Autowired
    private ReviewRepository reviews;

    @Autowired
    private DocumentRepository documents;

    @Autowired
    private MemberRepository members;

    @Autowired
    private ClauseRepository clauses;

    @Autowired
    private QuestionRepository questions;

    @Autowired
    private QuestionEvidenceRepository evidences;

    @Autowired
    private QuestionOptionRepository options;

    @Autowired
    private ReviewDeletionService deletion;

    @Autowired
    private ReviewQueryService reviewQuery;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    private final DocumentStorage storage = mock(DocumentStorage.class);
    private ReviewAnalysisLease lease;

    @BeforeEach
    void setUpLease() {
        lease = new ReviewAnalysisLease(jdbc, false);
    }

    @Test
    void commitsReservationAndRejectsDuplicateAndDeletionThenRecoversForRetry() throws Exception {
        var review = review();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        long clausesBefore = clauses.count();
        long id = review.getId();
        byte[] pdf = PdfFixture.pdf("Article 1 (Purpose)\nDocument text.");
        when(storage.get(anyString())).thenAnswer(ignored -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                    .isFalse();
            assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
            return Optional.of(new ByteArrayInputStream(pdf));
        });

        var modelEntered = new CountDownLatch(1);
        var finishFirstAttempt = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var service = service(request -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                    .isFalse();
            if (calls.incrementAndGet() == 1) {
                modelEntered.countDown();
                await(finishFirstAttempt);
                return ResponsesClient.Failure.TIMEOUT;
            }
            return new Completed(ReviewProductAnalyzerTest.PRODUCT_JSON);
        });

        try (var worker = Executors.newSingleThreadExecutor()) {
            var analysis = worker.submit(() -> service.prepare(1L, id));
            try {
                await(modelEntered);
                assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
                assertThatThrownBy(() -> service.prepare(1L, id)).satisfies(failure -> {
                    assertThat(((BusinessException) failure).getErrorCode()).isEqualTo(ErrorCode.REVIEW_PROCESSING);
                });
                assertThatThrownBy(() -> deletion.deleteOwned(1L, id)).satisfies(failure -> {
                    assertThat(((BusinessException) failure).getErrorCode()).isEqualTo(ErrorCode.REVIEW_PROCESSING);
                });
            } finally {
                finishFirstAttempt.countDown();
            }
            assertThatThrownBy(() -> analysis.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(BusinessException.class)
                    .satisfies(failure -> assertThat(((BusinessException) failure.getCause()).getErrorCode())
                            .isEqualTo(ErrorCode.AI_CALL_FAILED));
        }
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(service.prepare(1L, id).productType()).isEqualTo("Example policy");
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(id)).hasSize(2);
        assertThat(clauses.count()).isEqualTo(clausesBefore);
        assertThat(calls).hasValue(2);
    }

    @Test
    void rejectsUnownedMissingDocumentsAndOtherStagesBeforeExternalWork() {
        var review = review();
        saveDocument(review, DocumentType.TERMS);
        var fake = mock(ResponsesClient.class);
        var service = service(fake);
        assertThatThrownBy(() -> service.prepare(-1L, review.getId()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> service.prepare(1L, review.getId()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.REQUIRED_DOCUMENT_MISSING));
        assertThat(step(review.getId())).isEqualTo(ReviewStep.DOC_UPLOAD);

        review.moveTo(ReviewStep.QUESTION_SELECT);
        reviews.save(review);
        assertThatThrownBy(() -> service.prepare(1L, review.getId()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INVALID_REVIEW_STATUS));
        assertThat(step(review.getId())).isEqualTo(ReviewStep.QUESTION_SELECT);
        verifyNoInteractions(storage, fake);
    }

    @ParameterizedTest
    @CsvSource({
        "true, false, false, nonempty",
        "false, false, false, nonempty",
        "false, true, false, nonempty",
        "false, false, true, nonempty",
        "false, true, true, nonempty",
        "false, false, true, blank",
        "false, false, true, rejected",
        "false, false, true, mixed",
        "false, false, true, malformed",
        "false, false, true, timeout",
        "false, false, true, late",
        "false, false, true, partial-search"
    })
    void analyzesDocumentsSearchesCasesAndAtomicallySavesNumericQuestionOptions(
            boolean limited, boolean saveFails, boolean rabbitMode, String candidateOutcome) throws Exception {
        var review = review();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        long id = review.getId();
        byte[] termsPdf = PdfFixture.pdf("Cover", "Article 1 (Payment)\n1. Pay in 30% after proof.");
        byte[] guidePdf = PdfFixture.pdf("Cover", "Pay after proof.");
        when(storage.get(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            return Optional.of(new ByteArrayInputStream(key.equals("TERMS") ? termsPdf : guidePdf));
        });
        var calls = new AtomicInteger();
        var searchCalls = new AtomicInteger();
        ResponsesClient fake = request -> {
            calls.incrementAndGet();
            var expectedPhase = switch (request.schemaName()) {
                case "review_product_analysis" -> AnalysisPhase.READING_DOCUMENTS;
                case "review_question_drafts" -> AnalysisPhase.GENERATING_QUESTIONS;
                case QuestionReasonRewriter.SCHEMA_NAME -> AnalysisPhase.FINALIZING;
                default -> throw new AssertionError(request.schemaName());
            };
            assertThat(reviewQuery.getDetailSnapshot(1L, id).analysisPhase()).isEqualTo(expectedPhase);
            if (candidateOutcome.equals("late") && request.schemaName().equals("review_question_drafts")) {
                assertThat(request.timeout().isPositive()).isTrue();
            } else if (limited) {
                assertThat(request.timeout()).isEqualTo(Duration.ofSeconds(2));
            } else if (request.schemaName().equals(QuestionReasonRewriter.SCHEMA_NAME)) {
                assertThat(request.timeout()).isEqualTo(Duration.ofSeconds(20));
            } else {
                assertThat(request.timeout()).isNull();
            }
            return switch (request.schemaName()) {
                case "review_product_analysis" -> new Completed(ReviewProductAnalyzerTest.PRODUCT_JSON);
                case "review_question_drafts" -> {
                    String draft = QuestionDraftOutputTest.DRAFT;
                    String rejected = draft.replace("T1", "T99");
                    yield switch (candidateOutcome) {
                        case "blank", "partial-search" -> new Completed(QuestionDraftOutputTest.wrap());
                        case "late" ->
                            CompletableFuture.supplyAsync(
                                            () -> new Completed(QuestionDraftOutputTest.wrap()),
                                            CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS))
                                    .join();
                        case "rejected" -> new Completed(QuestionDraftOutputTest.wrap(rejected));
                        case "mixed" -> new Completed(QuestionDraftOutputTest.wrap(rejected, "{}"));
                        case "malformed" -> new Completed("{");
                        case "timeout" -> ResponsesClient.Failure.TIMEOUT;
                        default -> new Completed(QuestionDraftOutputTest.wrap(draft));
                    };
                }
                case QuestionReasonRewriter.SCHEMA_NAME -> new Completed("{\"Q1\":\"Check the proof requirement.\"}");
                default -> throw new AssertionError(request.schemaName());
            };
        };
        var requestTimeout = limited ? Duration.ofSeconds(2) : null;
        var settings = new ReviewProductAnalyzer.Settings(
                "test-model", requestTimeout, limited ? Duration.ofSeconds(15) : null);
        var queued = new ArrayDeque<Runnable>();
        var optionWriter = options;
        if (saveFails) {
            optionWriter = mock(QuestionOptionRepository.class);
            when(optionWriter.save(org.mockito.ArgumentMatchers.any()))
                    .thenThrow(new IllegalStateException("option save failed"));
        }
        var workflow = new ReviewQuestionAnalysisService(
                reviews,
                documents,
                new ReviewProductAnalyzer(storage, fake, mapper, settings),
                storage,
                fake,
                (DisputeSearchService) query -> {
                    assertThat(reviewQuery.getDetailSnapshot(1L, id).analysisPhase())
                            .isEqualTo(AnalysisPhase.SELECTING_TARGETS);
                    int call = searchCalls.incrementAndGet();
                    if (candidateOutcome.equals("partial-search") && !query.equals("claim")) {
                        return SectionBench.mockServices().search().search(query);
                    }
                    if ((call == 1 && !candidateOutcome.equals("late")) || candidateOutcome.equals("partial-search")) {
                        throw new BusinessException(
                                ErrorCode.AI_CALL_FAILED, java.util.Map.of("reason", "EMBEDDING_TIMEOUT"));
                    }
                    return java.util.List.of();
                },
                questions,
                evidences,
                optionWriter,
                transactions,
                mapper,
                "test-model",
                requestTimeout,
                candidateOutcome.equals("late") ? Duration.ofSeconds(4) : limited ? Duration.ofSeconds(120) : null,
                queued::add,
                lease,
                rabbitMode ? new ReviewAnalysisJobs(jdbc) : null);

        workflow.submit(1L, id);
        assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
        assertThat(calls).hasValue(0);
        assertThat(questions.findByReviewIdOrderByIdAsc(id)).isEmpty();
        assertThatThrownBy(() -> workflow.submit(1L, id))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.REVIEW_PROCESSING));
        boolean fails = saveFails
                || java.util.Set.of("mixed", "malformed", "timeout", "late", "partial-search")
                        .contains(candidateOutcome);
        if (rabbitMode) {
            var jobId = jdbc.queryForObject("SELECT id FROM review_analysis_jobs WHERE review_id = ?", UUID.class, id);
            assertThat(queued).isEmpty();
            workflow.runQueued(jobId);
            workflow.runQueued(jobId);
            assertThat(jdbc.queryForObject("SELECT state FROM review_analysis_jobs WHERE id = ?", String.class, jobId))
                    .isEqualTo(fails ? "FAILED" : "SUCCEEDED");
        } else {
            assertThat(queued).hasSize(1);
            queued.remove().run();
        }

        var detail = reviewQuery.getDetailSnapshot(1L, id);
        var savedQuestions = questions.findByReviewIdOrderByIdAsc(id);
        if (fails) {
            assertThat(detail.currentStep()).isEqualTo(ReviewStep.DOC_UPLOAD);
            assertThat(detail.documents()).hasSize(2);
            assertThat(savedQuestions).isEmpty();
            if (candidateOutcome.equals("late") || candidateOutcome.equals("partial-search")) {
                assertThat(calls).hasValue(2);
                assertThat(jdbc.queryForList("SELECT s3_path FROM documents WHERE review_id = ?", String.class, id))
                        .containsExactlyInAnyOrder("TERMS", "PRODUCT_GUIDE");
            }
            return;
        }
        assertThat(detail.currentStep()).isEqualTo(ReviewStep.QUESTION_SELECT);
        if (!candidateOutcome.equals("nonempty")) {
            assertThat(savedQuestions).isEmpty();
            assertThat(calls).hasValue(2);
            assertThat(jdbc.queryForList("SELECT s3_path FROM documents WHERE review_id = ?", String.class, id))
                    .containsExactlyInAnyOrder("TERMS", "PRODUCT_GUIDE");
            if (candidateOutcome.equals("blank")) {
                String url = "/api/v1/reviews/{reviewId}/questions";
                mvc.perform(get(url, id))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data").isEmpty());
                mvc.perform(post(url, id)
                                .contentType("application/json")
                                .content("{\"questionText\":\"암 입원비는 1회 입원당 최대 며칠까지 지급되나요?\"}"))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.data.questionId").isNumber());
                mvc.perform(get(url, id))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data[0].sourceType").value("MANUAL"));
            }
            return;
        }
        assertThat(savedQuestions).hasSize(1);
        var savedQuestion = savedQuestions.getFirst();
        assertThat(savedQuestion.getStatus().name()).isEqualTo("DRAFT");
        assertThat(savedQuestion.getGenerationReason()).isEqualTo("Check the proof requirement.");
        assertThat(savedQuestion.getKeyPhrases()).isEqualTo("Pay after proof.");
        var savedOptions = options.findByQuestionIdOrderByOptionKeyAsc(savedQuestion.getId());
        assertThat(savedOptions).hasSize(3);
        assertThat(savedOptions).extracting(option -> option.getOptionText()).containsExactlyInAnyOrder("1", "2", "3");
        assertThat(savedOptions).filteredOn(option -> option.isCorrect()).hasSize(1);
        assertThat(evidences.findByQuestionIdIn(java.util.List.of(savedQuestion.getId())))
                .hasSize(2);
        assertThat(calls).hasValue(3);
        assertThat(searchCalls).hasValue(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void releasesReservationAfterStorageAcquisitionOrStreamTimeout(boolean acquisition) throws Exception {
        var review = review();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        var stream = mock(InputStream.class);
        var timeout = new SocketTimeoutException();
        String termsKey = DocumentType.TERMS.name();
        if (acquisition) {
            when(storage.get(termsKey)).thenThrow(new StorageException(FailureReason.FAILED, timeout));
        } else {
            when(storage.get(termsKey)).thenReturn(Optional.of(stream));
            when(stream.readNBytes(org.mockito.ArgumentMatchers.anyInt())).thenThrow(timeout);
        }
        var fake = mock(ResponsesClient.class);
        assertThatThrownBy(() -> service(fake).prepare(1L, review.getId()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR));
        assertThat(step(review.getId())).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(review.getId()))
                .hasSize(2);
        if (!acquisition) {
            verify(stream).close();
        }
        verifyNoInteractions(fake);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"success", "timeout", "429", "invalid", "extra-field", "throws", "short-budget", "full-fallback"
            })
    void compactReasonPostprocessingPreservesVerifiedQuestions(String scenario) throws Exception {
        var review = review();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        boolean fullFallback = scenario.equals("full-fallback");
        byte[] termsPdf = fullFallback
                ? PdfFixture.pdf("Front", "Article 1 (Benefit)\n1. Remit in 30% by rule.")
                : PdfFixture.pdf("Cover", "Article 1 (Payment)\n1. Pay in 30% after proof.");
        byte[] guidePdf = fullFallback
                ? PdfFixture.pdf("Disclosure", "Notice details.")
                : PdfFixture.pdf("Cover", "Pay after proof.");
        when(storage.get(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            return Optional.of(new ByteArrayInputStream(key.equals("TERMS") ? termsPdf : guidePdf));
        });
        var calls = new AtomicInteger();
        var rewriteCalls = new AtomicInteger();
        ResponsesClient fake = request -> {
            calls.incrementAndGet();
            return switch (request.schemaName()) {
                case "review_product_analysis" -> new Completed(ReviewProductAnalyzerTest.PRODUCT_JSON);
                case "review_question_drafts" -> {
                    assertThat(request.content().stream()
                                    .filter(ResponsesClient.Pdf.class::isInstance)
                                    .count())
                            .isEqualTo(fullFallback ? 2 : 1);
                    yield new Completed(QuestionDraftOutputTest.wrap(QuestionDraftOutputTest.DRAFT));
                }
                case QuestionReasonRewriter.SCHEMA_NAME -> {
                    rewriteCalls.incrementAndGet();
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                            .isFalse();
                    assertThat(request.timeout()).isEqualTo(Duration.ofSeconds(20));
                    assertThat(request.content()).hasSize(1);
                    assertThat(((ResponsesClient.Text) request.content().getFirst()).text())
                            .contains("Potential confusion", "Can I claim?", "Pay after proof.", "30%");
                    yield switch (scenario) {
                        case "success" -> new Completed("{\"Q1\":\"The customer may expect payment before proof.\"}");
                        case "timeout" -> ResponsesClient.Failure.TIMEOUT;
                        case "429" -> new ResponsesClient.HttpFailure(429);
                        case "invalid" -> new Completed("{\"Q1\":\" \"}");
                        case "extra-field" -> new Completed("{\"Q1\":\"Changed\",\"questionText\":\"Do not accept\"}");
                        case "throws" -> throw new IllegalStateException("upstream transport error");
                        default -> throw new AssertionError("Unexpected rewrite in " + scenario);
                    };
                }
                default -> throw new AssertionError(request.schemaName());
            };
        };
        var settings = new ReviewProductAnalyzer.Settings("test-model", null, null);
        var workflow = new ReviewQuestionAnalysisService(
                reviews,
                documents,
                new ReviewProductAnalyzer(storage, fake, mapper, settings),
                storage,
                fake,
                query -> java.util.List.of(),
                questions,
                evidences,
                options,
                transactions,
                mapper,
                "test-model",
                null,
                scenario.equals("short-budget") ? Duration.ofSeconds(15) : null,
                Runnable::run,
                lease,
                null);

        var result = workflow.analyze(1L, review.getId());
        var question = questions.findByReviewIdOrderByIdAsc(review.getId()).getFirst();
        assertThat(question.getQuestionText()).isEqualTo("Can I claim?");
        assertThat(question.getGenerationReason())
                .isEqualTo(
                        scenario.equals("success")
                                ? "The customer may expect payment before proof."
                                : "Potential confusion");
        assertThat(question.getSourceType().name()).isEqualTo("MISUNDERSTANDING");
        assertThat(result.questions().getFirst().options()).hasSize(3);
        assertThat(options.findByQuestionIdOrderByOptionKeyAsc(question.getId()))
                .filteredOn(option -> option.isCorrect())
                .extracting(option -> option.getOptionText())
                .containsExactly("1");
        assertThat(evidences.findByQuestionIdIn(java.util.List.of(question.getId())))
                .hasSize(2);
        assertThat(step(review.getId())).isEqualTo(ReviewStep.QUESTION_SELECT);
        boolean skipped = fullFallback || scenario.equals("short-budget");
        assertThat(calls).hasValue(skipped ? 2 : 3);
        assertThat(rewriteCalls).hasValue(skipped ? 0 : 1);
    }

    private ReviewAnalysisService service(ResponsesClient fake) {
        var settings = new ReviewProductAnalyzer.Settings("test-model", Duration.ofSeconds(2), Duration.ofSeconds(15));
        return new ReviewAnalysisService(
                reviews, documents, transactions, new ReviewProductAnalyzer(storage, fake, mapper, settings));
    }

    @Test
    void recoversAfterBackgroundFailureWithoutRemovingDocuments() throws StorageException {
        var review = review();
        var id = review.getId();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        var queued = new ArrayDeque<Runnable>();
        when(storage.get("TERMS")).thenThrow(new IllegalStateException("storage unavailable"));

        questionWorkflow(transactions, queued::add).submit(1L, id);
        assertThat(reviewQuery.getDetailSnapshot(1L, id).currentStep()).isEqualTo(ReviewStep.ANALYZING);
        queued.remove().run();

        var detail = reviewQuery.getDetailSnapshot(1L, id);
        assertThat(detail.currentStep()).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(storedPhase(id)).isNull();
        assertThat(questions.findByReviewIdOrderByIdAsc(id)).isEmpty();
        assertThat(detail.documents()).hasSize(2);
    }

    @Test
    void recoversAfterExecutorRejectionWithoutStartingAnalysis() {
        var review = review();
        var id = review.getId();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        var workflow = questionWorkflow(transactions, job -> {
            assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
            throw new RejectedExecutionException();
        });

        assertThatThrownBy(() -> workflow.submit(1L, id))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.REVIEW_ANALYSIS_BUSY));

        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(id)).hasSize(2);
        verifyNoInteractions(storage);
    }

    @Test
    void doesNotSubmitIfReservationTransactionFailsToCommit() {
        var review = review();
        var id = review.getId();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        var failingTransactions = mock(PlatformTransactionManager.class);
        when(failingTransactions.getTransaction(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> transactions.getTransaction(call.getArgument(0)));
        org.mockito.Mockito.doAnswer(call -> {
                    transactions.rollback(call.getArgument(0));
                    throw new TransactionSystemException("reservation commit failed");
                })
                .when(failingTransactions)
                .commit(org.mockito.ArgumentMatchers.any());
        var worker = mock(Executor.class);

        assertThatThrownBy(() -> questionWorkflow(failingTransactions, worker).submit(1L, id))
                .isInstanceOf(TransactionSystemException.class);
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
        verifyNoInteractions(worker, storage);
    }

    private ReviewQuestionAnalysisService questionWorkflow(PlatformTransactionManager manager, Executor executor) {
        return questionWorkflow(manager, executor, null);
    }

    private ReviewQuestionAnalysisService questionWorkflow(
            PlatformTransactionManager manager, Executor executor, ReviewAnalysisJobs jobs) {
        var fake = mock(ResponsesClient.class);
        var settings = new ReviewProductAnalyzer.Settings("test-model", null, null);
        return new ReviewQuestionAnalysisService(
                reviews,
                documents,
                new ReviewProductAnalyzer(storage, fake, mapper, settings),
                storage,
                fake,
                query -> java.util.List.of(),
                questions,
                evidences,
                options,
                manager,
                mapper,
                "test-model",
                null,
                null,
                executor,
                lease,
                jobs);
    }

    @Test
    void renewsLiveQueuedWorkAndRecoversAnExpiredAttemptWithoutStartingIt() {
        var review = review();
        var id = review.getId();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        var queued = new ArrayDeque<Runnable>();
        questionWorkflow(transactions, queued::add).submit(1L, id);
        jdbc.update("""
                UPDATE reviews SET analysis_lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '15' SECOND
                WHERE id = ?
                """, id);
        lease.maintain();
        assertThat(jdbc.queryForObject("""
                SELECT analysis_lease_expires_at > CURRENT_TIMESTAMP + INTERVAL '1' MINUTE
                FROM reviews WHERE id = ?
                """, Boolean.class, id)).isTrue();

        expireLease(id);
        new ReviewAnalysisLease(jdbc, false).maintain();
        queued.remove().run();

        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(id)).hasSize(2);
        verifyNoInteractions(storage);
    }

    @Test
    void oldWorkerCannotRenewSaveOrResetANewerAttempt() {
        var id = review().getId();
        var oldAttempt = UUID.randomUUID();
        var newAttempt = UUID.randomUUID();
        lease.start(id, oldAttempt);
        lease.recordPhase(id, oldAttempt, AnalysisPhase.READING_DOCUMENTS);
        expireLease(id);
        lease.recordPhase(id, oldAttempt, AnalysisPhase.FINALIZING);
        assertThat(storedPhase(id)).isEqualTo(AnalysisPhase.READING_DOCUMENTS.name());
        assertThat(reviewQuery.getDetailSnapshot(1L, id).analysisPhase()).isNull();
        lease.maintain();
        assertThat(storedPhase(id)).isNull();
        lease.start(id, newAttempt);
        lease.recordPhase(id, newAttempt, AnalysisPhase.SELECTING_TARGETS);
        lease.recordPhase(id, oldAttempt, AnalysisPhase.FINALIZING);
        assertThat(storedPhase(id)).isEqualTo(AnalysisPhase.SELECTING_TARGETS.name());

        assertThat(lease.renew(id, oldAttempt)).isFalse();
        assertThat(lease.finish(id, oldAttempt, true)).isFalse();
        assertThat(lease.finish(id, oldAttempt, false)).isFalse();
        assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
        assertThat(lease.finish(id, newAttempt, true)).isTrue();
        assertThat(step(id)).isEqualTo(ReviewStep.QUESTION_SELECT);
        assertThat(storedPhase(id)).isNull();
    }

    @Test
    void recoversLegacyRowsOnlyWhenEnabledAfterDrain() {
        var id = review().getId();
        jdbc.update("""
                UPDATE reviews SET current_step = 'ANALYZING', updated_at = CURRENT_TIMESTAMP - INTERVAL '6' MINUTE
                WHERE id = ?
                """, id);

        lease.maintain();
        assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
        new ReviewAnalysisLease(jdbc, true).maintain();
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
    }

    @Test
    void returnsToDocUploadAfterThreeExpiredQueueExecutions() {
        var review = review();
        var id = review.getId();
        saveDocument(review, DocumentType.TERMS);
        saveDocument(review, DocumentType.PRODUCT_GUIDE);
        var jobs = new ReviewAnalysisJobs(jdbc);
        var workflow = questionWorkflow(transactions, Runnable::run, jobs);
        var recovery = new ReviewAnalysisRecovery(jobs, lease, transactions);
        workflow.submit(1L, id);
        var jobId = jdbc.queryForObject("SELECT id FROM review_analysis_jobs WHERE review_id = ?", UUID.class, id);

        for (int run = 1; run <= 3; run++) {
            var attempt = UUID.randomUUID();
            assertThat(lease.claimQueued(id, jobId, attempt)).isTrue();
            assertThat(jobs.start(jobId, attempt)).isTrue();
            lease.recordPhase(id, attempt, AnalysisPhase.REVIEWING_QUESTIONS);
            assertThat(storedPhase(id)).isEqualTo(AnalysisPhase.REVIEWING_QUESTIONS.name());
            expireLease(id);
            lease.maintain(); // The legacy thread reaper must leave a queued job for the queue reaper.
            assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
            recovery.recoverExpired();
            assertThat(storedPhase(id)).isNull();
            assertThat(jobs.find(jobId).orElseThrow().runs()).isEqualTo(run);
        }

        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(jobs.dueForDispatch()).doesNotContain(jobId);
        assertThat(documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(id)).hasSize(2);
        workflow.submit(1L, id);
        assertThat(jobs.find(jobId)).isEmpty();
        workflow.runQueued(jobId);
        assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
        verifyNoInteractions(storage);
    }

    @Test
    void capsWorkerRenewalAtAbsoluteDeadline() {
        var id = review().getId();
        var attempt = UUID.randomUUID();
        lease.start(id, attempt);
        var cutoff = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP + INTERVAL '30' SECOND", OffsetDateTime.class);
        lease.track(id, attempt, cutoff);

        lease.maintain();
        var expiry = jdbc.queryForObject(
                "SELECT analysis_lease_expires_at FROM reviews WHERE id = ?", OffsetDateTime.class, id);
        assertThat(expiry.toInstant()).isEqualTo(cutoff.toInstant());

        lease.track(id, attempt, cutoff.minusMinutes(1));
        assertThat(lease.renew(id, attempt)).isFalse();
        expireLease(id);
        lease.maintain();
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(lease.finish(id, attempt, true)).isFalse();
    }

    private String storedPhase(long reviewId) {
        return jdbc.queryForObject("SELECT analysis_phase FROM reviews WHERE id = ?", String.class, reviewId);
    }

    private void expireLease(Long reviewId) {
        jdbc.update("""
                UPDATE reviews SET analysis_lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1' SECOND
                WHERE id = ?
                """, reviewId);
    }

    private Review review() {
        return reviews.save(
                Review.builder().member(members.findById(1L).orElseThrow()).build());
    }

    private void saveDocument(Review review, DocumentType type) {
        documents.save(Document.builder()
                .review(review)
                .documentType(type)
                .s3Path(type.name())
                .originalFilename(type.name() + ".pdf")
                .version(1L)
                .build());
    }

    private ReviewStep step(long id) {
        return reviews.findById(id).orElseThrow().getCurrentStep();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }
}
