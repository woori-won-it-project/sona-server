package com.sona.api.global.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openai.core.http.Headers;
import com.openai.errors.BadRequestException;
import com.openai.errors.InternalServerException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.RateLimitException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 이슈 #136: 페르소나 GPT 호출 재시도 (429·5xx·시간 초과만, 최대 3번, Retry-After 존중) */
class LlmRetryTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final List<Duration> sleeps = new ArrayList<>();
    private final LlmRetry retry = new LlmRetry(registry, sleeps::add);

    @Test
    void 요청이_많다는_429는_Retry_After_만큼_기다렸다가_다시_불러_성공한다() {
        var calls = new AtomicInteger();
        var rateLimited = OpenAiLlmClient.failure(
                "persona_read",
                RateLimitException.builder()
                        .headers(Headers.builder().put("retry-after", "2").build())
                        .build());

        String result = retry.call("persona_read", () -> {
            if (calls.incrementAndGet() <= 2) {
                throw rateLimited;
            }
            return "memo";
        });

        assertThat(result).isEqualTo("memo");
        assertThat(calls).hasValue(3);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2));
        assertThat(registry.get("sona.llm.retries")
                        .tag("prompt", "persona_read")
                        .tag("reason", "rate_limit")
                        .counter()
                        .count())
                .isEqualTo(2);
        assertThat(registry.get("sona.llm.rate.limited")
                        .tag("prompt", "persona_read")
                        .counter()
                        .count())
                .isEqualTo(2);
    }

    @Test
    void 요청이_잘못된_400은_다시_부르지_않고_바로_실패한다() {
        var calls = new AtomicInteger();
        var badRequest = OpenAiLlmClient.failure(
                "persona_answer",
                BadRequestException.builder().headers(Headers.builder().build()).build());

        assertThatThrownBy(() -> retry.call("persona_answer", () -> {
                    calls.incrementAndGet();
                    throw badRequest;
                }))
                .isSameAs(badRequest);
        assertThat(calls).hasValue(1);
        assertThat(sleeps).isEmpty();
        assertThat(registry.find("sona.llm.retries").counter()).isNull();
    }

    @Test
    void 서버_오류가_계속되면_3번_더_부르고_실패한다_기다림은_지수_백오프와_지터() {
        var calls = new AtomicInteger();
        var serverError = OpenAiLlmClient.failure(
                "persona_read",
                InternalServerException.builder()
                        .statusCode(503)
                        .headers(Headers.builder().build())
                        .build());

        assertThatThrownBy(() -> retry.call("persona_read", () -> {
                    calls.incrementAndGet();
                    throw serverError;
                }))
                .isSameAs(serverError);
        assertThat(calls).hasValue(1 + LlmRetry.MAX_RETRIES);
        assertThat(sleeps).hasSize(3);
        assertThat(sleeps.get(0)).isBetween(Duration.ofMillis(500), Duration.ofMillis(1000));
        assertThat(sleeps.get(1)).isBetween(Duration.ofMillis(1000), Duration.ofMillis(2000));
        assertThat(sleeps.get(2)).isBetween(Duration.ofMillis(2000), Duration.ofMillis(4000));
    }

    @Test
    void 실패_종류를_SDK_예외에서_가린다() {
        var timeout = OpenAiLlmClient.failure("persona_read", new OpenAIIoException("read timed out"));
        assertThat(timeout.retryable()).isTrue();
        assertThat(timeout.status()).isEmpty();

        var rateLimited = OpenAiLlmClient.failure(
                "persona_read",
                RateLimitException.builder()
                        .headers(Headers.builder().put("retry-after-ms", "1500").build())
                        .build());
        assertThat(rateLimited.retryable()).isTrue();
        assertThat(rateLimited.status()).hasValue(429);
        assertThat(rateLimited.retryAfter()).hasValue(Duration.ofMillis(1500));

        var badRequest = OpenAiLlmClient.failure(
                "persona_read",
                BadRequestException.builder().headers(Headers.builder().build()).build());
        assertThat(badRequest.retryable()).isFalse();
        assertThat(badRequest.status()).hasValue(400);

        assertThat(OpenAiLlmClient.failure("persona_read", new IllegalStateException("parse"))
                        .retryable())
                .isFalse();
        // 너무 긴 Retry-After 는 60초까지만 기다린다
        assertThat(LlmRetry.delay(new LlmCallException("x", null, true, 429, Duration.ofMinutes(10)), 0))
                .isEqualTo(Duration.ofSeconds(60));
    }
}
