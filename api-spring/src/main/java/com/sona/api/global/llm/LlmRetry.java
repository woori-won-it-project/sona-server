package com.sona.api.global.llm;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 페르소나 GPT 호출 재시도 (이슈 #136). 81명 실험에서 호출 하나만 실패해도 실험 전체가 FAILED 가 되어, 다시 부르면 될 실패만 다시 부른다.
 *
 * <ul>
 *   <li>다시 부르는 실패: 429, 5xx, 시간 초과·연결 끊김 ({@link LlmCallException#retryable()}). 400 같은 요청 오류·거절·잘림은 바로 실패
 *   <li>최대 {@value #MAX_RETRIES}번 더 부른다
 *   <li>기다리는 시간: 서버가 Retry-After 를 주면 그 시간(최대 {@link #MAX_RETRY_AFTER}), 아니면 1초·2초·4초 지수 백오프에 지터(50~100%)
 * </ul>
 *
 * 메트릭 (태그에 ID 를 넣지 않는다): {@code sona.llm.retries}(prompt, reason=rate_limit|server_error|timeout) 는 다시 부른 횟수,
 * {@code sona.llm.rate.limited}(prompt) 는 429 를 받은 횟수(마지막 실패 포함).
 */
@Slf4j
@Component
public class LlmRetry {

    static final int MAX_RETRIES = 3;
    static final Duration BASE_DELAY = Duration.ofSeconds(1);
    static final Duration MAX_DELAY = Duration.ofSeconds(30);
    static final Duration MAX_RETRY_AFTER = Duration.ofSeconds(60);

    /** 기다리기 (테스트에서 바꾼다) */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final MeterRegistry registry;
    private final Sleeper sleeper;

    @Autowired
    public LlmRetry(MeterRegistry registry) {
        this(registry, duration -> Thread.sleep(duration.toMillis()));
    }

    LlmRetry(MeterRegistry registry, Sleeper sleeper) {
        this.registry = registry;
        this.sleeper = sleeper;
    }

    public <T> T call(String purpose, Supplier<T> attempt) {
        for (int retry = 0; ; retry++) {
            try {
                return attempt.get();
            } catch (LlmCallException failure) {
                String reason = reason(failure);
                if ("rate_limit".equals(reason)) {
                    Counter.builder("sona.llm.rate.limited")
                            .description("LLM 429 응답 수")
                            .tag("prompt", purpose)
                            .register(registry)
                            .increment();
                }
                if (!failure.retryable() || retry >= MAX_RETRIES) {
                    throw failure;
                }
                Duration delay = delay(failure, retry);
                Counter.builder("sona.llm.retries")
                        .description("LLM 호출 재시도 수")
                        .tag("prompt", purpose)
                        .tag("reason", reason)
                        .register(registry)
                        .increment();
                log.warn(
                        "LLM 재시도 purpose={} retry={}/{} reason={} status={} delayMs={}",
                        purpose,
                        retry + 1,
                        MAX_RETRIES,
                        reason,
                        failure.status().orElse(null),
                        delay.toMillis());
                try {
                    sleeper.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
    }

    static Duration delay(LlmCallException failure, int retry) {
        if (failure.retryAfter().isPresent()) {
            Duration after = failure.retryAfter().get();
            return after.isNegative() ? Duration.ZERO : min(after, MAX_RETRY_AFTER);
        }
        Duration backoff = min(BASE_DELAY.multipliedBy(1L << retry), MAX_DELAY);
        double jitter = 0.5 + ThreadLocalRandom.current().nextDouble() * 0.5;
        return Duration.ofMillis(Math.round(backoff.toMillis() * jitter));
    }

    private static String reason(LlmCallException failure) {
        Integer status = failure.status().orElse(null);
        if (status == null) {
            return "timeout";
        }
        if (status == 429) {
            return "rate_limit";
        }
        return status >= 500 ? "server_error" : "client_error";
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
