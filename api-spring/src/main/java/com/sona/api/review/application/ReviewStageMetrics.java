package com.sona.api.review.application;

import com.sona.api.review.domain.ReviewStep;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * sona.review.stage (Gauge, 태그 stage): 단계별 검수 건수. 1분마다 GROUP BY 쿼리 한 번으로 집계한다.
 * 진행 중 검수는 current_step 값, 완료된 검수는 stage=COMPLETED. 건수가 없는 단계도 0 으로 보인다.
 */
@Slf4j
@Component
public class ReviewStageMetrics {

    static final String COMPLETED = "COMPLETED";
    private static final String QUERY =
            "SELECT status, current_step, COUNT(*) FROM reviews GROUP BY status, current_step";

    private final JdbcTemplate jdbc;
    private final MultiGauge gauge;

    public ReviewStageMetrics(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.gauge = MultiGauge.builder("sona.review.stage")
                .description("단계별 검수 건수 (진행 중은 current_step, 완료는 COMPLETED)")
                .register(registry);
    }

    @Scheduled(initialDelay = 5_000, fixedDelay = 60_000)
    public void refresh() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (ReviewStep step : ReviewStep.values()) {
            counts.put(step.name(), 0L);
        }
        counts.put(COMPLETED, 0L);
        try {
            jdbc.query(QUERY, rs -> {
                String stage = COMPLETED.equals(rs.getString(1)) ? COMPLETED : rs.getString(2);
                counts.merge(stage, rs.getLong(3), Long::sum);
            });
        } catch (DataAccessException e) {
            log.warn("검수 단계별 건수 집계 실패 ({}). 이전 값을 유지합니다.", e.getClass().getSimpleName());
            return;
        }
        gauge.register(
                counts.entrySet().stream()
                        .map(e -> MultiGauge.Row.of(Tags.of("stage", e.getKey()), e.getValue()))
                        .toList(),
                true);
    }
}
