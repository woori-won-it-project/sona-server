package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ReviewQuestionAnalysisUnitTest {
    private static final long MEMBER_ID = 17L;
    private static final long REVIEW_ID = 31L;
    private static final String TERMS_KEY = "terms";
    private static final String GUIDE_KEY = "guide";
    private static final String SEARCH = "90일 면책기간";
    private static final ResponsesClient.Completed EMPTY_QUESTIONS = new ResponsesClient.Completed("""
                    {"caseBasedQuestions":[],"misunderstandingQuestions":[]}
                    """);

    private final ReviewRepository reviews = mock(ReviewRepository.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final ReviewProductAnalyzer analyzer = mock(ReviewProductAnalyzer.class);
    private final DocumentStorage storage = mock(DocumentStorage.class);
    private final ResponsesClient client = mock(ResponsesClient.class);
    private final DisputeSearchService disputeSearch = mock(DisputeSearchService.class);
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final QuestionEvidenceRepository evidences = mock(QuestionEvidenceRepository.class);
    private final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
    private final ReviewAnalysisLease lease = mock(ReviewAnalysisLease.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    @BeforeEach
    void prepareReview() {
        when(reviews.lockOwnedForAnalysis(REVIEW_ID, MEMBER_ID))
                .thenReturn(Optional.of(Review.builder().title("합성 검수").build()));
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        document(DocumentType.TERMS, TERMS_KEY);
        document(DocumentType.PRODUCT_GUIDE, GUIDE_KEY);
    }

    @Test
    void finishesAnEmptySuccessfulAnalysisWithoutWritingQuestions() throws IOException {
        preparePdfAnalysis(List.of());
        when(client.respond(any())).thenReturn(EMPTY_QUESTIONS);

        var result = service(Runnable::run).analyze(MEMBER_ID, REVIEW_ID);

        assertThat(result.questions()).isEmpty();
        verifyAttemptFinished(true);
        verifyNoInteractions(questions, evidences, options);
    }

    @Test
    void retriesATransientSearchFailureAndFinishesIfTheRetrySucceeds() throws IOException {
        preparePdfAnalysis(List.of(SEARCH));
        when(disputeSearch.search(SEARCH)).thenThrow(searchTimeout()).thenReturn(List.of());
        when(client.respond(any())).thenReturn(EMPTY_QUESTIONS);

        var result = service(Runnable::run).analyze(MEMBER_ID, REVIEW_ID);

        assertThat(result.questions()).isEmpty();
        verify(disputeSearch, times(2)).search(SEARCH);
        verifyAttemptFinished(true);
        verifyNoInteractions(questions, evidences, options);
    }

    @Test
    void releasesTheAttemptAndSkipsQuestionGenerationIfSearchRemainsUnavailable() {
        when(analyzer.analyze(TERMS_KEY, GUIDE_KEY)).thenReturn(product(List.of(SEARCH)));
        when(disputeSearch.search(SEARCH)).thenThrow(searchTimeout());

        assertAnalysisFailure(
                () -> service(Runnable::run).analyze(MEMBER_ID, REVIEW_ID), "DISPUTE_SEARCH", "EMBEDDING_TIMEOUT");

        verify(disputeSearch, times(2)).search(SEARCH);
        verifyAttemptFinished(false);
        verifyNoInteractions(storage, client, questions, evidences, options);
    }

    @ParameterizedTest
    @MethodSource("failedUpstreamResponses")
    void releasesAQuestionGenerationFailureWithoutPersistingQuestions(
            ResponsesClient.Result response, String expectedReason) throws IOException {
        preparePdfAnalysis(List.of());
        when(client.respond(any())).thenReturn(response);

        assertAnalysisFailure(
                () -> service(Runnable::run).analyze(MEMBER_ID, REVIEW_ID), "QUESTION_GENERATION", expectedReason);

        verifyAttemptFinished(false);
        verifyNoInteractions(questions, evidences, options);
    }

    static List<Arguments> failedUpstreamResponses() {
        return List.of(
                Arguments.of(ResponsesClient.Failure.TIMEOUT, "UPSTREAM_TIMEOUT"),
                Arguments.of(new ResponsesClient.HttpFailure(503), "UPSTREAM_HTTP_ERROR"),
                Arguments.of(new ResponsesClient.Incomplete("limit"), "UPSTREAM_INCOMPLETE"),
                Arguments.of(new ResponsesClient.Refused(), "UPSTREAM_REFUSED"));
    }

    @Test
    void failsMalformedQuestionOutputInsteadOfTreatingItAsAnEmptySuccess() throws IOException {
        preparePdfAnalysis(List.of());
        when(client.respond(any())).thenReturn(new ResponsesClient.Completed("{}"));

        assertAnalysisFailure(
                () -> service(Runnable::run).analyze(MEMBER_ID, REVIEW_ID),
                "EVIDENCE_VALIDATION",
                "INVALID_MODEL_RESPONSE");

        verifyAttemptFinished(false);
        verifyNoInteractions(questions, evidences, options);
    }

    @Test
    void releasesTheReservedAttemptWhenTheExecutorRejectsSubmission() {
        Executor saturated = command -> {
            throw new RejectedExecutionException();
        };

        assertThatThrownBy(() -> service(saturated).submit(MEMBER_ID, REVIEW_ID))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.REVIEW_ANALYSIS_BUSY));

        UUID attempt = verifyAttemptFinished(false);
        verify(lease).track(REVIEW_ID, attempt);
        verify(lease).untrack(attempt);
        verifyNoInteractions(analyzer, storage, client, disputeSearch, questions);
    }

    private ReviewQuestionAnalysisService service(Executor executor) {
        return new ReviewQuestionAnalysisService(
                reviews,
                documents,
                analyzer,
                storage,
                client,
                disputeSearch,
                questions,
                evidences,
                options,
                transactions,
                new ObjectMapper(),
                "test-model",
                Duration.ofSeconds(5),
                Duration.ofMinutes(3),
                executor,
                lease,
                null);
    }

    private UUID verifyAttemptFinished(boolean succeeded) {
        var attempt = ArgumentCaptor.forClass(UUID.class);
        verify(lease).start(eq(REVIEW_ID), attempt.capture());
        verify(lease).finish(REVIEW_ID, attempt.getValue(), succeeded);
        return attempt.getValue();
    }

    private void preparePdfAnalysis(List<String> searchTerms) throws IOException {
        when(analyzer.analyze(TERMS_KEY, GUIDE_KEY)).thenReturn(product(searchTerms));
        when(lease.finish(eq(REVIEW_ID), any(UUID.class), anyBoolean())).thenReturn(true);
        byte[] pdf = syntheticPdf();
        when(storage.get(TERMS_KEY)).thenAnswer(call -> Optional.of(new ByteArrayInputStream(pdf)));
        when(storage.get(GUIDE_KEY)).thenAnswer(call -> Optional.of(new ByteArrayInputStream(pdf)));
    }

    private void document(DocumentType type, String key) {
        var document = mock(Document.class);
        when(document.getS3Path()).thenReturn(key);
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(REVIEW_ID, type))
                .thenReturn(Optional.of(document));
    }

    private static ProductAnalysis product(List<String> searchTerms) {
        return new ProductAnalysis("TEST", List.of(), List.of(), List.of(), searchTerms);
    }

    private static BusinessException searchTimeout() {
        return new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", "EMBEDDING_TIMEOUT"));
    }

    private static void assertAnalysisFailure(ThrowingCallable analyze, String stage, String reason) {
        assertThatThrownBy(analyze).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED);
            assertThat(failure.getDetails()).containsEntry("stage", stage).containsEntry("reason", reason);
        });
    }

    private static byte[] syntheticPdf() throws IOException {
        try (var pdf = new PDDocument();
                var bytes = new ByteArrayOutputStream()) {
            var page = new PDPage();
            pdf.addPage(page);
            try (var text = new PDPageContentStream(pdf, page)) {
                text.beginText();
                text.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                text.newLineAtOffset(50, 730);
                text.showText("Synthetic insurance conditions.");
                text.endText();
            }
            pdf.save(bytes);
            return bytes.toByteArray();
        }
    }
}
