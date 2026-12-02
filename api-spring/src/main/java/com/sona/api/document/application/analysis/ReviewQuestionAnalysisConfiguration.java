package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.llm.LlmMetrics;
import com.sona.api.global.openai.OpenAiResponsesClient;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.ReviewRepository;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;

@Slf4j
@Configuration(proxyBeanMethods = false)
class ReviewQuestionAnalysisConfiguration {
    static final String UNAVAILABLE_REASON = "REVIEW_ANALYSIS_AI_UNAVAILABLE";
    static final String STORAGE_UNAVAILABLE_REASON = "REVIEW_ANALYSIS_STORAGE_UNAVAILABLE";

    @Bean
    @Profile("!mock & !test")
    ReviewAnalysisLease reviewAnalysisLease(JdbcTemplate jdbc, Environment environment) {
        return new ReviewAnalysisLease(
                jdbc, environment.getProperty("sona.question.analysis.recover-legacy", Boolean.class, false));
    }

    @Bean
    @Profile("!mock & !test")
    ThreadPoolTaskExecutor reviewAnalysisExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("review-analysis-");
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(4);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        return executor;
    }

    /**
     * 분석 모델(sona.question.analysis.model, 없으면 sona.question.validation.model)과 OPENAI_API_KEY 가 모두 있어야 실제 분석을 한다.
     * 하나라도 없으면(공용 서버처럼 AI 를 쓰지 않는 환경) 앱 시작은 막지 않고, 분석 요청만 AI_CALL_FAILED 로 거절한다.
     * 문서 저장소(S3)가 없어도 앱은 뜨고, 분석 요청만 STORAGE_UNAVAILABLE 로 거절한다 (이슈 #82).
     */
    @Bean
    @Profile("!mock & !test")
    ReviewQuestionAnalysis reviewQuestionAnalysisService(
            ReviewRepository reviews,
            DocumentRepository documents,
            ObjectProvider<DocumentStorage> storages,
            DisputeSearchService disputeSearch,
            QuestionRepository questions,
            QuestionEvidenceRepository evidences,
            QuestionOptionRepository options,
            ObjectMapper mapper,
            Environment environment,
            PlatformTransactionManager transactions,
            ObjectProvider<LlmMetrics> metrics,
            @Qualifier("reviewAnalysisExecutor") Executor executor,
            ReviewAnalysisLease lease,
            ObjectProvider<ReviewAnalysisJobs> jobs) {
        DocumentStorage storage = storages.getIfAvailable();
        if (storage == null) {
            // 시작 경고는 DocumentStorageStartupCheck 가 한 번만 남긴다
            return (memberId, reviewId) -> {
                throw new BusinessException(
                        ErrorCode.STORAGE_UNAVAILABLE, Map.of("reason", STORAGE_UNAVAILABLE_REASON));
            };
        }
        // application.yml 에 빈 기본값이 있어 getProperty(이름, 기본값) 의 기본값이 쓰이지 않으므로 빈 값을 직접 건너뛴다
        var model = firstNonBlank(
                environment.getProperty("sona.question.analysis.model", ""),
                environment.getProperty("sona.question.validation.model", ""));
        var key = environment.getProperty("OPENAI_API_KEY", "");
        if (model.isBlank() || key.isBlank()) {
            log.warn(
                    "문서 분석 AI 비활성: sona.question.analysis.model 또는 OPENAI_API_KEY 가 비어 있어 분석 요청은 AI_CALL_FAILED 로 거절합니다.");
            return (memberId, reviewId) -> {
                throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", UNAVAILABLE_REASON));
            };
        }
        var client = new OpenAiResponsesClient(mapper, environment, metrics.getIfAvailable());
        var timeout = configuredTimeout(environment, "sona.question.analysis.request-timeout-seconds");
        var totalTimeout = configuredTimeout(environment, "sona.question.analysis.total-timeout-seconds");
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
                executor,
                lease,
                jobs.getIfAvailable());
    }

    private static String firstNonBlank(String first, String second) {
        return first.isBlank() ? second : first;
    }

    private Duration configuredTimeout(Environment environment, String property) {
        Integer seconds = environment.getProperty(property, Integer.class);
        return seconds == null ? null : Duration.ofSeconds(seconds);
    }
}
