package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class RevisionJobsUnitTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final RevisionJobs jobs = new RevisionJobs(jdbc);
    private final UUID id = UUID.randomUUID();
    private final UUID attempt = UUID.randomUUID();
    private final UUID token = UUID.randomUUID();

    @Test
    void mapsJobRowsAndUsesConditionalUpdatesToPreserveOwnership() throws Exception {
        var row = mock(ResultSet.class);
        when(row.getObject(1, UUID.class)).thenReturn(id);
        when(row.getLong(2)).thenReturn(12L);
        when(row.getLong(3)).thenReturn(23L);
        when(row.getLong(4)).thenReturn(7L);
        when(row.getObject(5, UUID.class)).thenReturn(attempt);
        when(row.getInt(6)).thenReturn(2);
        when(jdbc.query(contains("FROM revision_suggestion_jobs"), any(RowMapper.class), any()))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
        when(jdbc.query(contains("WHERE state = 'RUNNING'"), any(RowMapper.class)))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
        when(jdbc.update(contains("publish_count = publish_count + 1"), eq(token), eq(id)))
                .thenReturn(1, 0);
        when(jdbc.update(contains("run_count = run_count + 1"), eq(attempt), eq(id)))
                .thenReturn(1, 0);
        when(jdbc.update(
                        contains("lease_expires_at > CURRENT_TIMESTAMP"),
                        eq("SUCCEEDED"),
                        isNull(),
                        eq(id),
                        eq(attempt)))
                .thenReturn(1);

        var expected = new RevisionJobs.Job(id, 12L, 23L, 7L, attempt, 2);
        assertThat(jobs.find(id)).contains(expected);
        assertThat(jobs.claimDispatch(id, token)).isTrue();
        assertThat(jobs.claimDispatch(id, token)).isFalse();
        assertThat(jobs.start(id, attempt)).isTrue();
        assertThat(jobs.start(id, attempt)).isFalse();

        assertThat(jobs.expired()).containsExactly(expected);
        jobs.insert(id, 12L, 23L, 7L);
        jobs.settleDispatch(id, token, true);
        jobs.settleDispatch(id, token, false);
        jobs.recover(expected, true);
        jobs.recover(expected, false);
        assertThat(jobs.finish(id, attempt, true, "IGNORED")).isTrue();
        assertThat(jobs.finish(id, attempt, false, "INTERNAL_ERROR")).isFalse();

        verify(jdbc).update(contains("DELETE FROM revision_suggestion_jobs"), eq(12L), eq(23L));
        verify(jdbc).update(contains("INSERT INTO revision_suggestion_jobs"), eq(id), eq(12L), eq(23L), eq(7L));
        verify(jdbc).update(contains("state = 'QUEUED'"), eq(id), eq(token));
        verify(jdbc).update(contains("CASE"), eq(id), eq(token));
        verify(jdbc)
                .update(contains("dispatch_after = CURRENT_TIMESTAMP"), eq("PENDING"), isNull(), eq(id), eq(attempt));
        verify(jdbc)
                .update(
                        contains("dispatch_after = CURRENT_TIMESTAMP"),
                        eq("FAILED"),
                        eq("RECOVERY_EXHAUSTED"),
                        eq(id),
                        eq(attempt));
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
