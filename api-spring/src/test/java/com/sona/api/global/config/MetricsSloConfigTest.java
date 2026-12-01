package com.sona.api.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Meter;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsProperties;
import org.springframework.boot.actuate.autoconfigure.metrics.ServiceLevelObjectiveBoundary;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * p95 용 고정 SLO 버킷 (이슈 #76). 버킷 수가 늘면 Grafana Cloud 시계열 한도를 많이 쓰므로 경계를 고정해 둔다.
 * application.yml 을 Spring Boot 와 같은 방식으로 읽어 세 Timer 의 경계가 그대로 바인딩되는지 본다.
 */
class MetricsSloConfigTest {

    @Test
    void 세_Timer에_고정_SLO_버킷이_설정되어_있다() throws Exception {
        var env = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        var props = new Binder(ConfigurationPropertySources.get(env))
                .bind("management.metrics", MetricsProperties.class)
                .get();
        var slo = props.getDistribution().getSlo();

        assertThat(seconds(slo.get("http.server.requests")))
                .containsExactly(0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0, 30.0);
        assertThat(seconds(slo.get("sona.llm.calls")))
                .containsExactly(1.0, 2.0, 5.0, 10.0, 20.0, 30.0, 60.0, 120.0, 300.0);
        assertThat(seconds(slo.get("sona.experiment.runs")))
                .containsExactly(10.0, 30.0, 60.0, 120.0, 300.0, 600.0, 1200.0, 1800.0, 3600.0, 7200.0);
        // 기본 히스토그램(계열당 56~59 버킷)은 켜지 않는다
        assertThat(props.getDistribution().getPercentilesHistogram()).isEmpty();
    }

    private static double[] seconds(ServiceLevelObjectiveBoundary[] boundaries) {
        return Arrays.stream(boundaries)
                .mapToDouble(b -> Duration.ofNanos(b.getValue(Meter.Type.TIMER).longValue())
                                .toNanos()
                        / 1e9)
                .toArray();
    }
}
