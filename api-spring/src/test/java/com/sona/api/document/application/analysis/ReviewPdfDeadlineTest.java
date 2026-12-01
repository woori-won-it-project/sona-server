package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Request;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ReviewPdfDeadlineTest {
    private static final Duration TOTAL = Duration.ofSeconds(8);
    private final AtomicLong now = new AtomicLong();
    private final DocumentStorage storage = mock(DocumentStorage.class);
    private final ResponsesClient client = mock(ResponsesClient.class);
    private final ReviewProductAnalyzer extractor = new ReviewProductAnalyzer(
            storage,
            client,
            new ObjectMapper(),
            new ReviewProductAnalyzer.Settings("test-model", Duration.ofSeconds(3), TOTAL),
            now::get);

    @Test
    void expiredStorageAcquisitionClosesTheStreamBeforeReadingOrOpeningAnotherObject() throws Exception {
        var stream = mock(InputStream.class);
        when(storage.get("terms")).thenAnswer(ignored -> {
            now.set(TOTAL.toNanos());
            return Optional.of(stream);
        });
        assertDeadlineFailure();
        verify(stream).close();
        verify(stream, never()).readNBytes(org.mockito.ArgumentMatchers.anyInt());
        verify(storage, never()).get("guide");
        verifyNoInteractions(client);
    }

    @Test
    void clampsRequestToRemainingTimeAndRejectsALateCompletedResult() throws Exception {
        byte[] terms = PdfFixture.pdf("Article 1\nTerms text.");
        byte[] guide = PdfFixture.pdf("Guide text.");
        when(storage.get("guide")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(guide)));
        when(storage.get("terms")).thenAnswer(ignored -> {
            now.set(TOTAL.minusSeconds(1).toNanos());
            return Optional.of(new ByteArrayInputStream(terms));
        });
        var sent = ArgumentCaptor.forClass(Request.class);
        when(client.respond(sent.capture())).thenAnswer(ignored -> {
            now.set(TOTAL.toNanos());
            return new Completed(ReviewProductAnalyzerTest.PRODUCT_JSON);
        });

        assertDeadlineFailure();
        assertThat(sent.getAllValues()).hasSize(1);
        assertThat(sent.getValue().timeout()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void acceptsAResponseBeyondTheFormerDefaultWhenBothTimeoutsAreUnset() throws Exception {
        byte[] pdf = PdfFixture.pdf("Document text.");
        when(storage.get("terms")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(pdf)));
        when(storage.get("guide")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(pdf)));
        var sent = ArgumentCaptor.forClass(Request.class);
        when(client.respond(sent.capture())).thenAnswer(ignored -> {
            now.set(Duration.ofMinutes(5).toNanos());
            return new Completed(ReviewProductAnalyzerTest.PRODUCT_JSON);
        });
        var unlimited = new ReviewProductAnalyzer(
                storage,
                client,
                new ObjectMapper(),
                new ReviewProductAnalyzer.Settings("test-model", null, null),
                now::get);

        assertThat(unlimited.analyze("terms", "guide")).isNotNull();
        assertThat(sent.getValue().timeout()).isNull();
    }

    private void assertDeadlineFailure() {
        assertThatThrownBy(() -> extractor.analyze("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
    }
}
