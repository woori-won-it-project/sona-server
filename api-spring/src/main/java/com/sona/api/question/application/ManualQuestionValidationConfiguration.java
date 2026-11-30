package com.sona.api.question.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.OpenAiResponsesClient;
import com.sona.api.global.openai.ResponsesClient;
import java.io.IOException;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
class ManualQuestionValidationConfiguration {

    @Bean
    ManualQuestionValidator manualQuestionValidator(
            Environment environment,
            ObjectProvider<DocumentStorage> storageProvider,
            ObjectProvider<ResponsesClient> clientProvider,
            ObjectMapper mapper)
            throws IOException {
        if (environment.matchesProfiles("mock | test")
                || !environment.getProperty("sona.question.validation.enabled", Boolean.class, false)) {
            return unavailable();
        }
        var model = environment.getProperty("sona.question.validation.model", "");
        var key = environment.getProperty("OPENAI_API_KEY", "");
        if (model.isBlank() || key.isBlank()) {
            return unavailable();
        }
        var storage = storageProvider.getIfAvailable();
        if (storage == null) {
            return unavailable();
        }
        var client = clientProvider.getIfAvailable(() -> new OpenAiResponsesClient(mapper, environment));
        return new PdfManualQuestionValidator(
                storage, client, mapper, model, requestTimeout(environment, "validation"));
    }

    @Bean
    ManualQuestionOptionGenerator manualQuestionOptionGenerator(
            Environment environment,
            ObjectProvider<DocumentStorage> storageProvider,
            ObjectProvider<ResponsesClient> clientProvider,
            ObjectMapper mapper)
            throws IOException {
        if (environment.matchesProfiles("mock | test")) {
            return (text, key, guideKey) -> new ManualQuestionOptionGenerator.GeneratedQuestion(
                    java.util.List.of(
                            new ManualQuestionOptionGenerator.GeneratedOption("90", false, true),
                            new ManualQuestionOptionGenerator.GeneratedOption("180", true, false),
                            new ManualQuestionOptionGenerator.GeneratedOption("730", false, false)),
                    DocumentType.PRODUCT_GUIDE,
                    1,
                    "모의 근거 문장입니다.",
                    java.util.List.of("모의 근거 문장입니다."));
        }
        var model = environment.getProperty(
                "sona.question.options.model", environment.getProperty("sona.question.validation.model", ""));
        var key = environment.getProperty("OPENAI_API_KEY", "");
        var storage = storageProvider.getIfAvailable();
        if (model.isBlank() || key.isBlank() || storage == null) {
            return (text, termsKey, guideKey) -> {
                throw new BusinessException(
                        ErrorCode.AI_CALL_FAILED, java.util.Map.of("reason", "MANUAL_QUESTION_AI_UNAVAILABLE"));
            };
        }
        var client = clientProvider.getIfAvailable(() -> new OpenAiResponsesClient(mapper, environment));
        return new PdfManualQuestionOptionGenerator(
                storage, client, mapper, model, requestTimeout(environment, "options"));
    }

    private Duration requestTimeout(Environment environment, String operation) {
        return Duration.ofSeconds(
                environment.getProperty("sona.question." + operation + ".request-timeout-seconds", Integer.class, 90));
    }

    private ManualQuestionValidator unavailable() {
        return (text, key, suggestCorrection) -> {
            throw new BusinessException(
                    ErrorCode.AI_CALL_FAILED, java.util.Map.of("reason", "MANUAL_QUESTION_AI_UNAVAILABLE"));
        };
    }
}
