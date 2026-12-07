package com.sona.api.review.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

class ReviewStageMetricsUnitTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ReviewStageMetrics metrics = new ReviewStageMetrics(jdbc, registry);

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void groupsCompletedReviewsAcrossStepsAndKeepsLastSnapshotOnReadFailure() throws Exception {
        var row = mock(ResultSet.class);
        when(row.getString(1)).thenReturn("COMPLETED", "COMPLETED", "IN_PROGRESS");
        when(row.getString(2)).thenReturn("DOC_UPLOAD");
        when(row.getLong(3)).thenReturn(2L, 3L, 4L);
        doAnswer(call -> {
                    RowCallbackHandler handler = call.getArgument(1);
                    handler.processRow(row);
                    handler.processRow(row);
                    handler.processRow(row);
                    return null;
                })
                .doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(jdbc)
                .query(contains("GROUP BY"), any(RowCallbackHandler.class));

        metrics.refresh();
        assertThat(count("COMPLETED")).isEqualTo(5);
        assertThat(count("DOC_UPLOAD")).isEqualTo(4);
        assertThat(count("PERSONA_SELECT")).isZero();

        metrics.refresh();
        assertThat(count("COMPLETED")).isEqualTo(5);
        assertThat(count("DOC_UPLOAD")).isEqualTo(4);
    }

    private double count(String stage) {
        return registry.get("sona.review.stage").tag("stage", stage).gauge().value();
    }
}
