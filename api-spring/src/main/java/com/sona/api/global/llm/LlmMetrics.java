package com.sona.api.global.llm;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * LLM 호출 메트릭을 한 곳에서 기록한다. 태그에는 provider·model·prompt·outcome·type 만 넣는다.
 * 회원·검수·실험 ID 같은 값은 시계열이 끝없이 늘어나므로 절대 태그로 쓰지 않는다.
 *
 * <ul>
 *   <li>sona.llm.calls (Timer): provider, model, prompt(호출 이름 예: persona_read), outcome(success|failure)
 *   <li>sona.llm.tokens (Counter): type(input|output), provider, model
 *   <li>sona.llm.cost.usd (Counter): provider, model. 토큰 × sona.llm.pricing.{model} 단가(USD / 100만 토큰), 설정 없으면 0
 * </ul>
 */
@Component
public class LlmMetrics {

    public static final String SUCCESS = "success";
    public static final String FAILURE = "failure";
    public static final String MOCK = "mock";

    private static final double PER_TOKENS = 1_000_000d;

    private final MeterRegistry registry;
    private final Map<String, Price> pricing;

    public LlmMetrics(MeterRegistry registry, Environment environment) {
        this.registry = registry;
        this.pricing = Binder.get(environment)
                .bind("sona.llm.pricing", Bindable.mapOf(String.class, Price.class))
                .orElse(Map.of());
    }

    /** 모델별 단가 (USD / 100만 토큰) */
    public record Price(double input, double output) {}

    public void record(
            String provider,
            String model,
            String prompt,
            String outcome,
            Duration took,
            long inputTokens,
            long outputTokens) {
        Timer.builder("sona.llm.calls")
                .description("LLM 호출 시간과 횟수")
                .tag("provider", provider)
                .tag("model", model)
                .tag("prompt", prompt)
                .tag("outcome", outcome)
                .register(registry)
                .record(took);
        tokens("input", provider, model).increment(inputTokens);
        tokens("output", provider, model).increment(outputTokens);
        Counter.builder("sona.llm.cost.usd")
                .description("LLM 예상 비용 (설정 단가 × 토큰)")
                .tag("provider", provider)
                .tag("model", model)
                .register(registry)
                .increment(cost(model, inputTokens, outputTokens));
    }

    /** mock provider: AI 를 부르지 않지만 호출 흐름이 보이도록 provider=mock, model=mock, 토큰 0 으로 남긴다 */
    public void recordMock(String prompt) {
        record(MOCK, MOCK, prompt, SUCCESS, Duration.ZERO, 0, 0);
    }

    double cost(String model, long inputTokens, long outputTokens) {
        Price price = pricing.get(model);
        if (price == null) {
            return 0;
        }
        return (inputTokens * price.input() + outputTokens * price.output()) / PER_TOKENS;
    }

    private Counter tokens(String type, String provider, String model) {
        return Counter.builder("sona.llm.tokens")
                .description("LLM 토큰 수")
                .tag("type", type)
                .tag("provider", provider)
                .tag("model", model)
                .register(registry);
    }
}
