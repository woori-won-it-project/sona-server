package com.sona.api.global.llm;

import java.time.Duration;
import java.util.Optional;

/**
 * LLM 호출이 실패하거나 응답이 비었을 때. 실험은 FAILED 로 끝난다.
 *
 * <p>{@link #retryable()} 은 다시 부르면 될 수도 있는 실패(429·5xx·시간 초과·연결 끊김)인지, {@link #retryAfter()} 는 서버가 알려 준 대기
 * 시간(Retry-After)이다. 재시도 여부는 {@link LlmRetry} 가 정한다 (이슈 #136).
 */
public class LlmCallException extends RuntimeException {

    private final boolean retryable;
    private final Integer status;
    private final Duration retryAfter;

    public LlmCallException(String message) {
        this(message, null, false, null, null);
    }

    public LlmCallException(String message, Throwable cause) {
        this(message, cause, false, null, null);
    }

    public LlmCallException(String message, Throwable cause, boolean retryable, Integer status, Duration retryAfter) {
        super(message, cause);
        this.retryable = retryable;
        this.status = status;
        this.retryAfter = retryAfter;
    }

    public boolean retryable() {
        return retryable;
    }

    /** HTTP 상태 코드. 응답을 못 받았으면(시간 초과 등) 빈 값 */
    public Optional<Integer> status() {
        return Optional.ofNullable(status);
    }

    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
