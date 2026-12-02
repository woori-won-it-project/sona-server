package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AnalysisStageMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AnalysisStageMetrics metrics = new AnalysisStageMetrics(registry);

    @Test
    void 실패한_단계만_failure_나머지는_success_로_단계별_시간을_남긴다() {
        var stages = new LinkedHashMap<String, Long>();
        stages.put("PRODUCT_ANALYSIS", 4_000L);
        stages.put("QUESTION_GENERATION", 30_000L);
        stages.put("RECOVERY", 5L);

        metrics.record("pdf", stages, "QUESTION_GENERATION");

        var product = registry.get("sona.analysis.stage")
                .tags("pipeline", "pdf", "stage", "PRODUCT_ANALYSIS", "outcome", "success")
                .timer();
        assertThat(product.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(4_000);
        assertThat(registry.get("sona.analysis.stage")
                        .tags("stage", "QUESTION_GENERATION", "outcome", "failure")
                        .timer()
                        .count())
                .isEqualTo(1);
        assertThat(registry.get("sona.analysis.stage")
                        .tags("stage", "RECOVERY", "outcome", "success")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @Test
    void 태그는_pipeline_stage_outcome_만_쓴다() {
        var stages = new LinkedHashMap<String, Long>();
        stages.put("DISPUTE_SEARCH", 800L);
        metrics.record("section", stages, null);

        for (Meter meter : registry.getMeters()) {
            assertThat(meter.getId().getTags()).extracting(Tag::getKey).containsOnly("pipeline", "stage", "outcome");
        }
    }
}
