package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesClient.Request;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ReviewProductAnalyzerTest {
    static final String PRODUCT_JSON = """
            {"productType":"Example policy","characteristics":["Term protection"],
             "majorCoverages":["Payment"],"contractConditions":["Payment only after claim"],
             "searchTermCandidates":["claim","payment"]}
            """;
    private final DocumentStorage storage = mock(DocumentStorage.class);

    @Test
    void submitsTheTwoUnmodifiedOriginalsInOneRequestAndParsesProductAnalysis() throws Exception {
        byte[] terms = PdfFixture.pdf("Terms", "", "Limit");
        byte[] guide = PdfFixture.pdf("Guide", "Disclosure");
        stub("terms", terms);
        stub("guide", guide);
        var requests = new ArrayList<Request>();
        var analysis = extractor(request -> {
                    requests.add(request);
                    return new Completed(PRODUCT_JSON);
                })
                .analyze("terms", "guide");

        assertThat(analysis)
                .isEqualTo(new ProductAnalysis(
                        "Example policy",
                        List.of("Term protection"),
                        List.of("Payment"),
                        List.of("Payment only after claim"),
                        List.of("claim", "payment")));
        assertThat(requests).hasSize(1);
        var request = requests.getFirst();
        assertThat(request.schemaName()).isEqualTo("review_product_analysis");
        assertThat(request.schema().path("additionalProperties").booleanValue()).isFalse();
        assertThat(request.content()).hasSize(2).allMatch(Pdf.class::isInstance);
        var termsAttachment = (Pdf) request.content().get(0);
        var guideAttachment = (Pdf) request.content().get(1);
        assertThat(termsAttachment.filename()).isEqualTo("terms.pdf");
        assertThat(guideAttachment.filename()).isEqualTo("product-guide.pdf");
        assertThat(termsAttachment.bytes()).isEqualTo(terms);
        assertThat(guideAttachment.bytes()).isEqualTo(guide);
    }

    @Test
    void stopsBeforeCallingTheModelWhenOneDocumentIsNotAPdf() throws Exception {
        stub("terms", PdfFixture.pdf("Terms"));
        stub("guide", new byte[] {0, 1, 2});
        var client = mock(ResponsesClient.class);
        assertThatThrownBy(() -> extractor(client).analyze("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails()).containsEntry("reason", "TEXT_PDF_REQUIRED"));
        verifyNoInteractions(client);
    }

    @Test
    void doesNotRequirePdfBoxTextBeforeSubmittingTheOriginals() throws Exception {
        stub("terms", PdfFixture.pdf(""));
        stub("guide", PdfFixture.pdf("Guide"));
        assertThat(extractor(request -> new Completed(PRODUCT_JSON))
                        .analyze("terms", "guide")
                        .productType())
                .isEqualTo("Example policy");
    }

    @Test
    void rejectsARefusedRequest() throws Exception {
        stub("terms", PdfFixture.pdf("Terms"));
        stub("guide", PdfFixture.pdf("Guide"));
        assertThatThrownBy(() ->
                        extractor(request -> new ResponsesClient.Refused()).analyze("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
    }

    @Test
    void retriesOnlyOnceWithTheRemainingBudgetAfterTimeout() throws Exception {
        stub("terms", PdfFixture.pdf("Terms"));
        stub("guide", PdfFixture.pdf("Guide"));
        var now = new java.util.concurrent.atomic.AtomicLong();
        var requests = new ArrayList<Request>();
        var analyzer = new ReviewProductAnalyzer(
                storage,
                request -> {
                    requests.add(request);
                    now.set(Duration.ofSeconds(90).toNanos());
                    return ResponsesClient.Failure.TIMEOUT;
                },
                new ObjectMapper(),
                new ReviewProductAnalyzer.Settings("test-model", Duration.ofSeconds(90), Duration.ofSeconds(200)),
                now::get);
        assertThatThrownBy(() -> analyzer.analyze("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails()).containsEntry("reason", "UPSTREAM_TIMEOUT"));
        assertThat(requests)
                .extracting(Request::timeout)
                .containsExactly(Duration.ofSeconds(90), Duration.ofSeconds(45));
    }

    private ReviewProductAnalyzer extractor(ResponsesClient client) {
        return new ReviewProductAnalyzer(
                storage,
                client,
                new ObjectMapper(),
                new ReviewProductAnalyzer.Settings("test-model", Duration.ofSeconds(2), Duration.ofSeconds(8)));
    }

    private void stub(String key, byte[] bytes) throws IOException {
        when(storage.get(key)).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(bytes)));
    }
}
