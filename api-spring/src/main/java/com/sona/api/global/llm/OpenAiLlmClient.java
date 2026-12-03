package com.sona.api.global.llm;

import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.http.Headers;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.ReasoningEffort;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.StructuredChatCompletion;
import com.openai.models.chat.completions.StructuredChatCompletionCreateParams;
import com.openai.models.completions.CompletionUsage;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * OpenAI GPT 호출 (sona.llm.provider=openai 일 때만). 승인된 81명 실험(이슈 #30)은 파일럿에서 gpt-6-luna 로 냈다.
 * 호출 설정은 파일럿 scripts/common_llm.py call_openai 와 같다 (이슈 #44).
 *
 * <ul>
 *   <li>생각 기능: 끄는 호출(페르소나 읽기·답하기 등)은 reasoning_effort=none, 켜는 호출(보기 만들기)은 medium
 *   <li>응답: outputType(record) 모양의 JSON schema(strict) 로만 받는다
 *   <li>출력 한도: 생각 토큰도 한도에 들어가므로 요청 값의 3배, 최소 4000
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "sona.llm.provider", havingValue = "openai")
public class OpenAiLlmClient implements LlmClient {

    static final long MIN_COMPLETION_TOKENS = 4000;
    static final long TOKEN_MULTIPLIER = 3;

    private final OpenAIClient client;
    /** 재시도 없는 클라이언트: 부르는 쪽이 LlmRetry 로 다시 부를 때 (이슈 #136) */
    private final OpenAIClient onceClient;

    private final String model;
    private final LlmMetrics metrics;

    public OpenAiLlmClient(
            @Value("${sona.llm.api-key:}") String apiKey,
            @Value("${sona.llm.model}") String model,
            LlmMetrics metrics) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("sona.llm.provider=openai 인데 OPENAI_API_KEY 가 비어 있습니다.");
        }
        this.client = OpenAIOkHttpClient.builder().apiKey(apiKey).maxRetries(3).build();
        this.onceClient = client.withOptions(options -> options.maxRetries(0));
        this.model = model;
        this.metrics = metrics;
    }

    @Override
    public <T> T call(String purpose, String prompt, Class<T> outputType, boolean deepThinking, long maxTokens) {
        return invoke(client, purpose, prompt, outputType, deepThinking, maxTokens);
    }

    @Override
    public <T> T callOnce(String purpose, String prompt, Class<T> outputType, boolean deepThinking, long maxTokens) {
        return invoke(onceClient, purpose, prompt, outputType, deepThinking, maxTokens);
    }

    private <T> T invoke(
            OpenAIClient client,
            String purpose,
            String prompt,
            Class<T> outputType,
            boolean deepThinking,
            long maxTokens) {
        StructuredChatCompletionCreateParams<T> params = params(model, prompt, outputType, deepThinking, maxTokens);

        long started = System.currentTimeMillis();
        String outcome = LlmMetrics.FAILURE;
        CompletionUsage usage = null;
        try {
            StructuredChatCompletion<T> completion = client.chat().completions().create(params);
            usage = completion.usage().orElse(null); // 응답이 잘리거나 거절돼도 쓴 토큰은 비용에 넣는다
            StructuredChatCompletion.Choice<T> choice = completion.choices().stream()
                    .findFirst()
                    .orElseThrow(() -> new LlmCallException(purpose + ": 응답이 없습니다."));
            if (choice.message().refusal().isPresent()) {
                throw new LlmCallException(purpose + ": 모델이 응답을 거절했습니다.");
            }
            if (ChatCompletion.Choice.FinishReason.LENGTH.equals(choice.finishReason())) {
                throw new LlmCallException(purpose + ": 출력 한도를 넘어 응답이 잘렸습니다.");
            }
            T result = choice.message().content().orElseThrow(() -> new LlmCallException(purpose + ": 응답에 글이 없습니다."));
            log.info("LLM 호출 완료 purpose={} model={} {}ms", purpose, model, System.currentTimeMillis() - started);
            outcome = LlmMetrics.SUCCESS;
            return result;
        } catch (LlmCallException e) {
            throw e;
        } catch (RuntimeException e) {
            throw failure(purpose, e);
        } finally {
            metrics.record(
                    "openai",
                    model,
                    purpose,
                    outcome,
                    Duration.ofMillis(System.currentTimeMillis() - started),
                    usage == null ? 0 : usage.promptTokens(),
                    usage == null ? 0 : usage.completionTokens());
        }
    }

    /**
     * SDK 예외를 재시도 정보가 든 실패로 바꾼다. 429·408·5xx 와 시간 초과·연결 끊김(OpenAIIoException)만 다시 부를 만하다. Retry-After 는
     * retry-after-ms → retry-after(초 또는 HTTP 날짜) 순으로 읽는다
     */
    static LlmCallException failure(String purpose, RuntimeException e) {
        String message = purpose + ": LLM 호출 실패";
        if (e instanceof OpenAIServiceException service) {
            int status = service.statusCode();
            boolean retryable = status == 429 || status == 408 || status >= 500;
            return new LlmCallException(
                    message + " (" + status + ")", e, retryable, status, retryAfter(service.headers()));
        }
        if (e instanceof OpenAIIoException) {
            return new LlmCallException(message + " (연결·시간 초과)", e, true, null, null);
        }
        return new LlmCallException(message, e);
    }

    static Duration retryAfter(Headers headers) {
        try {
            var millis = headers.values("retry-after-ms");
            if (!millis.isEmpty()) {
                return Duration.ofMillis(
                        Math.round(Double.parseDouble(millis.getFirst().strip())));
            }
            var after = headers.values("retry-after");
            if (after.isEmpty()) {
                return null;
            }
            String value = after.getFirst().strip();
            if (value.matches("\\d+(\\.\\d+)?")) {
                return Duration.ofMillis(Math.round(Double.parseDouble(value) * 1000));
            }
            var at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            Duration wait = Duration.between(ZonedDateTime.now(at.getZone()), at);
            return wait.isNegative() ? Duration.ZERO : wait;
        } catch (NumberFormatException | DateTimeParseException ignored) {
            return null;
        }
    }

    /** 요청 설정 (실제 호출 없이 테스트할 수 있게 분리) */
    static <T> StructuredChatCompletionCreateParams<T> params(
            String model, String prompt, Class<T> outputType, boolean deepThinking, long maxTokens) {
        return ChatCompletionCreateParams.builder()
                .model(model)
                .addUserMessage(prompt)
                .reasoningEffort(deepThinking ? ReasoningEffort.MEDIUM : ReasoningEffort.NONE)
                .maxCompletionTokens(completionTokens(maxTokens))
                .responseFormat(outputType)
                .build();
    }

    static long completionTokens(long maxTokens) {
        return Math.max(MIN_COMPLETION_TOKENS, TOKEN_MULTIPLIER * maxTokens);
    }
}
