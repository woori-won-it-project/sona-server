package com.sona.api.global.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class LlmMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void 호출_시간과_토큰과_설정_단가로_계산한_비용을_남긴다() {
        var env = new MockEnvironment()
                .withProperty("sona.llm.pricing.gpt-test.input", "2.0")
                .withProperty("sona.llm.pricing.gpt-test.output", "8.0");
        var metrics = new LlmMetrics(registry, env);

        metrics.record("openai", "gpt-test", "persona_read", LlmMetrics.SUCCESS, Duration.ofMillis(300), 1_000, 500);

        var calls = registry.get("sona.llm.calls")
                .tags("provider", "openai", "model", "gpt-test", "prompt", "persona_read", "outcome", "success")
                .timer();
        assertThat(calls.count()).isEqualTo(1);
        assertThat(calls.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(300);
        assertThat(registry.get("sona.llm.tokens")
                        .tags("type", "input")
                        .counter()
                        .count())
                .isEqualTo(1_000);
        assertThat(registry.get("sona.llm.tokens")
                        .tags("type", "output")
                        .counter()
                        .count())
                .isEqualTo(500);
        // (1000 × 2.0 + 500 × 8.0) / 1,000,000 = 0.006
        assertThat(registry.get("sona.llm.cost.usd").counter().count()).isCloseTo(0.006, within(1e-12));
    }

    @Test
    void 단가_설정이_없으면_비용은_0() {
        var metrics = new LlmMetrics(registry, new MockEnvironment());

        metrics.record("openai", "gpt-unknown", "persona_answer", LlmMetrics.FAILURE, Duration.ofMillis(10), 100, 50);

        assertThat(registry.get("sona.llm.cost.usd").counter().count()).isZero();
        assertThat(registry.get("sona.llm.calls")
                        .tags("outcome", "failure")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @Test
    void mock_은_provider와_model을_mock_으로_남긴다() {
        new LlmMetrics(registry, new MockEnvironment()).recordMock("revision_suggest");

        assertThat(registry.get("sona.llm.calls")
                        .tags("provider", "mock", "model", "mock", "prompt", "revision_suggest", "outcome", "success")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @Test
    void 태그_이름은_정해진_것만_쓴다() {
        var metrics = new LlmMetrics(registry, new MockEnvironment());
        metrics.record("openai", "gpt-test", "persona_read", LlmMetrics.SUCCESS, Duration.ZERO, 1, 1);

        // 회원·검수·실험 ID 같은 태그가 끼어들지 않았는지 (시계열 폭증 방지)
        for (Meter meter : registry.getMeters()) {
            assertThat(meter.getId().getTags())
                    .extracting(Tag::getKey)
                    .isSubsetOf("provider", "model", "prompt", "outcome", "type");
        }
    }
}
