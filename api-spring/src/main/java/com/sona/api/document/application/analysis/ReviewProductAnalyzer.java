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

public final class ReviewProductAnalyzer {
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
            var outcome = client.respond(new Request(
                    settings.model(),
                    instructions,
                    documents.originals(),
                    "review_product_analysis",
                    output.schema(),
                    remaining(started)));
            if (!(outcome instanceof Completed completed)) {
                throw AnalysisJson.invalid();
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

    private Duration remaining(long started) {
        long remaining = settings.totalTimeout().toNanos() - (nanoTime.getAsLong() - started);
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw AnalysisJson.invalid();
        }
        return Duration.ofNanos(Math.min(remaining, settings.requestTimeout().toNanos()));
    }

    public record Settings(String model, Duration requestTimeout, Duration totalTimeout) {
        public Settings {
            if (model.isBlank() || requestTimeout.toNanos() <= 0 || totalTimeout.toNanos() <= 0) {
                throw new IllegalArgumentException("Invalid PDF analysis settings");
            }
        }
    }
}
