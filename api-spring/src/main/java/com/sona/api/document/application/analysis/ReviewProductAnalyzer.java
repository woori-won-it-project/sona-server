package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Request;
import java.io.IOException;
import java.time.Duration;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ReviewProductAnalyzer {
    private static final Logger log = LoggerFactory.getLogger(ReviewProductAnalyzer.class);
    private static final Duration DOWNSTREAM_RESERVE = Duration.ofSeconds(65);
    private static final Duration MIN_RETRY_TIMEOUT = Duration.ofSeconds(20);

    private final DocumentStorage storage;
    private final ResponsesClient client;
    private final ProductAnalysisOutput output;
    private final String instructions;
    private final Settings settings;
    private final LongSupplier nanoTime;

    public ReviewProductAnalyzer(
            DocumentStorage storage, ResponsesClient client, ObjectMapper mapper, Settings settings) {
        this(storage, client, mapper, settings, System::nanoTime);
    }

    ReviewProductAnalyzer(
            DocumentStorage storage,
            ResponsesClient client,
            ObjectMapper mapper,
            Settings settings,
            LongSupplier nanoTime) {
        this.storage = storage;
        this.client = client;
        this.output = new ProductAnalysisOutput(mapper);
        this.instructions = AnalysisPrompt.read("review_product_analysis_v1.md");
        this.settings = settings;
        this.nanoTime = nanoTime;
    }

    public ProductAnalysis analyze(String termsKey, String productGuideKey) {
        long started = nanoTime.getAsLong();
        try {
            var documents = ReviewPdfDocuments.read(storage, termsKey, productGuideKey, () -> remaining(started));
            var outcome = respond(documents, remaining(started));
            if (ReviewUpstreamFailures.retryableResponse(outcome)
                    && !Thread.currentThread().isInterrupted()) {
                var retryTimeout = settings.totalTimeout() == null
                        ? settings.requestTimeout()
                        : limitRequestTimeout(
                                Duration.ofNanos(remainingNanos(started)).minus(DOWNSTREAM_RESERVE));
                if (retryTimeout == null || retryTimeout.compareTo(MIN_RETRY_TIMEOUT) >= 0) {
                    log.warn(
                            "Retrying review product analysis: failure={}, retryTimeoutMs={}",
                            ReviewUpstreamFailures.failedResponse(outcome).getDetails(),
                            retryTimeout == null ? "unlimited" : retryTimeout.toMillis());
                    outcome = respond(documents, retryTimeout);
                }
            }
            if (!(outcome instanceof Completed completed)) {
                throw ReviewUpstreamFailures.failedResponse(outcome);
            }
            remaining(started);
            var analysis = output.parse(completed.json());
            remaining(started);
            return analysis;
        } catch (IOException failure) {
            var exception = new BusinessException(ErrorCode.INTERNAL_ERROR);
            exception.initCause(failure);
            throw exception;
        }
    }

    private ResponsesClient.Result respond(ReviewPdfDocuments documents, Duration timeout) {
        return client.respond(new Request(
                settings.model(),
                instructions,
                documents.originals(),
                "review_product_analysis",
                output.schema(),
                timeout));
    }

    private long remainingNanos(long started) {
        return settings.totalTimeout().toNanos() - (nanoTime.getAsLong() - started);
    }

    private Duration remaining(long started) {
        if (Thread.currentThread().isInterrupted()) {
            throw AnalysisJson.invalid();
        }
        if (settings.totalTimeout() == null) {
            return settings.requestTimeout();
        }
        long remaining = remainingNanos(started);
        if (remaining <= 0) {
            throw AnalysisJson.invalid();
        }
        return limitRequestTimeout(Duration.ofNanos(remaining));
    }

    private Duration limitRequestTimeout(Duration budget) {
        var requestTimeout = settings.requestTimeout();
        return requestTimeout == null || budget.compareTo(requestTimeout) < 0 ? budget : requestTimeout;
    }

    public record Settings(String model, Duration requestTimeout, Duration totalTimeout) {
        public Settings {
            if (model.isBlank()
                    || (requestTimeout != null && requestTimeout.toNanos() <= 0)
                    || (totalTimeout != null && totalTimeout.toNanos() <= 0)) {
                throw new IllegalArgumentException("Invalid PDF analysis settings");
            }
        }
    }
}
