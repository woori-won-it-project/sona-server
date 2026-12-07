package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class ReviewAnalysisJobsUnitTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ReviewAnalysisJobs jobs = new ReviewAnalysisJobs(jdbc);
    private final UUID id = UUID.randomUUID();
    private final UUID attempt = UUID.randomUUID();
    private final UUID token = UUID.randomUUID();

    @Test
    void mapsJobRowsAndUsesConditionalUpdatesToPreserveOwnership() throws Exception {
        var row = mock(ResultSet.class);
        when(row.getObject(1, UUID.class)).thenReturn(id);
        when(row.getLong(2)).thenReturn(12L);
        when(row.getLong(3)).thenReturn(7L);
        when(row.getObject(4, UUID.class)).thenReturn(attempt);
        when(row.getInt(5)).thenReturn(2);
        when(jdbc.query(contains("FROM review_analysis_jobs"), any(RowMapper.class), any()))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
        when(jdbc.query(contains("WHERE j.state = 'RUNNING'"), any(RowMapper.class)))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
        when(jdbc.update(contains("publish_count = publish_count + 1"), eq(token), eq(id)))
                .thenReturn(1, 0);
        when(jdbc.update(contains("run_count = run_count + 1"), eq(attempt), eq(id)))
                .thenReturn(1, 0);
        when(jdbc.update(contains("SET state = ?, run_attempt = NULL"), eq("SUCCEEDED"), eq(id), eq(attempt)))
                .thenReturn(1);

        var expected = new ReviewAnalysisJobs.Job(id, 12L, 7L, attempt, 2);
        assertThat(jobs.find(id)).contains(expected);
        assertThat(jobs.claimDispatch(id, token)).isTrue();
        assertThat(jobs.claimDispatch(id, token)).isFalse();
        assertThat(jobs.start(id, attempt)).isTrue();
        assertThat(jobs.start(id, attempt)).isFalse();

        assertThat(jobs.expired()).containsExactly(expected);
        jobs.insert(id, 12L);
        jobs.settleDispatch(id, token, true);
        jobs.settleDispatch(id, token, false);
        jobs.recover(expected, true);
        jobs.recover(expected, false);
        assertThat(jobs.finish(id, attempt, true)).isTrue();
        assertThat(jobs.finish(id, attempt, false)).isFalse();

        verify(jdbc).update(contains("DELETE FROM review_analysis_jobs"), eq(12L));
        verify(jdbc).update(contains("INSERT INTO review_analysis_jobs"), eq(id), eq(12L));
        verify(jdbc).update(contains("state = 'QUEUED'"), eq(id), eq(token));
        verify(jdbc).update(contains("CASE"), eq(id), eq(token));
        verify(jdbc).update(contains("dispatch_after = CURRENT_TIMESTAMP"), eq("PENDING"), eq(id), eq(attempt));
        verify(jdbc).update(contains("dispatch_after = CURRENT_TIMESTAMP"), eq("FAILED"), eq(id), eq(attempt));
    }

    @Test
    void mapsDueIdsInDatabaseOrder() throws Exception {
        var row = mock(ResultSet.class);
        var second = mock(ResultSet.class);
        var next = UUID.randomUUID();
        when(row.getObject(1, UUID.class)).thenReturn(id);
        when(second.getObject(1, UUID.class)).thenReturn(next);
        when(jdbc.query(contains("ORDER BY dispatch_after, id"), any(RowMapper.class)))
                .thenAnswer(call -> {
                    var mapper = call.<RowMapper<?>>getArgument(1);
                    return List.of(mapper.mapRow(row, 0), mapper.mapRow(second, 1));
                });

        assertThat(jobs.dueForDispatch()).containsExactly(id, next);
    }
}
