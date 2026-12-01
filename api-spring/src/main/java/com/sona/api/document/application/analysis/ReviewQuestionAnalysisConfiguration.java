package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.global.openai.OpenAiResponsesClient;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.ReviewRepository;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
class ReviewQuestionAnalysisConfiguration {
    @Bean
    @Profile("!mock & !test")
    ReviewQuestionAnalysisService reviewQuestionAnalysisService(
            ReviewRepository reviews,
            DocumentRepository documents,
            DocumentStorage storage,
            DisputeSearchService disputeSearch,
            QuestionRepository questions,
            QuestionEvidenceRepository evidences,
            QuestionOptionRepository options,
            ObjectMapper mapper,
            Environment environment,
            PlatformTransactionManager transactions) {
        var model = environment.getProperty(
                "sona.question.analysis.model", environment.getProperty("sona.question.validation.model", ""));
        if (model.isBlank()) {
            throw new IllegalStateException("sona.question.analysis.model must be configured");
        }
        var client = new OpenAiResponsesClient(mapper, environment);
        var timeout = configuredTimeout(environment, "sona.question.analysis.request-timeout-seconds");
        var totalTimeout = configuredTimeout(environment, "sona.question.analysis.total-timeout-seconds");
        boolean compactInput =
                environment.getProperty("sona.question.analysis.compact-generation-input", Boolean.class, false);
        var analyzer = new ReviewProductAnalyzer(
                storage, client, mapper, new ReviewProductAnalyzer.Settings(model, timeout, totalTimeout));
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
                mapper,
                model,
                timeout,
                totalTimeout,
                compactInput);
    }

    private Duration configuredTimeout(Environment environment, String property) {
        Integer seconds = environment.getProperty(property, Integer.class);
        return seconds == null ? null : Duration.ofSeconds(seconds);
    }
}
