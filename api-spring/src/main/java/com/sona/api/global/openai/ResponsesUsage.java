package com.sona.api.global.openai;

import java.util.concurrent.atomic.LongAdder;

/**
 * 작업 한 건(예: 문서 분석 한 번)의 GPT 호출 수와 토큰 합계. 그 작업의 요청마다 {@link ResponsesClient.Request#withUsage(ResponsesUsage)}
 * 로 같은 객체를 싣는다. 스레드가 아니라 작업에 묶여 있고 여러 스레드가 동시에 더해도 안전하다 (병렬 생성 대비).
 *
 * <p>output 토큰에는 reasoning 토큰이 포함된다 (OpenAI usage 기준). reasoning 은 그중 생각에 쓴 양.
 */
public final class ResponsesUsage {
    private final LongAdder calls = new LongAdder();
    private final LongAdder input = new LongAdder();
    private final LongAdder output = new LongAdder();
    private final LongAdder reasoning = new LongAdder();

    /** 클라이언트 구현(또는 테스트용 가짜)이 호출 한 번을 셀 때 쓴다 */
    public void addCall() {
        calls.increment();
    }

    /** 클라이언트 구현(또는 테스트용 가짜)이 응답의 usage 를 더할 때 쓴다 */
    public void addTokens(long inputTokens, long outputTokens, long reasoningTokens) {
        input.add(inputTokens);
        output.add(outputTokens);
        reasoning.add(reasoningTokens);
    }

    public Snapshot snapshot() {
        return new Snapshot(calls.sum(), input.sum(), output.sum(), reasoning.sum());
    }

    public record Snapshot(long calls, long input, long output, long reasoning) {
        @Override
        public String toString() {
            return "{gptCalls=" + calls + ", input=" + input + ", output=" + output + ", reasoning=" + reasoning + "}";
        }
    }
}
