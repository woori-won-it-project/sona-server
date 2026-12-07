package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class ManualQuestionJobsUnitTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ManualQuestionJobs jobs = new ManualQuestionJobs(jdbc);
    private final UUID id = UUID.randomUUID();
    private final UUID attempt = UUID.randomUUID();
    private final UUID token = UUID.randomUUID();

    @Test
    void mapsJobRowsAndUsesConditionalUpdatesToPreserveOwnership() throws Exception {
        var row = mock(ResultSet.class);
        when(row.getObject("id", UUID.class)).thenReturn(id);
        when(row.getLong("review_id")).thenReturn(12L);
        when(row.getLong("member_id")).thenReturn(7L);
        when(row.getObject("target_question_id", Long.class)).thenReturn(23L);
        when(row.getString("question_text")).thenReturn("How many days?");
        when(row.getString("state")).thenReturn("PENDING");
        when(jdbc.query(contains("FROM manual_question_jobs"), any(RowMapper.class), any()))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));

        when(jdbc.update(contains("publish_count = publish_count + 1"), eq(token), eq(id)))
                .thenReturn(1, 0);
        when(jdbc.update(contains("run_count = run_count + 1"), eq(attempt), eq(id)))
                .thenReturn(1, 0);
        when(jdbc.update(
                        contains("lease_expires_at > CURRENT_TIMESTAMP"),
                        eq("SUCCEEDED"),
                        eq(23L),
                        isNull(),
                        isNull(),
                        eq(id),
                        eq(attempt)))
                .thenReturn(1);

        var expected =
                new ManualQuestionJobs.Job(id, 12L, 7L, 23L, "How many days?", null, "PENDING", null, null, null);
        assertThat(jobs.find(id)).contains(expected);
        assertThat(jobs.claimDispatch(id, token)).isTrue();
        assertThat(jobs.claimDispatch(id, token)).isFalse();
        assertThat(jobs.start(id, attempt)).isTrue();
        assertThat(jobs.start(id, attempt)).isFalse();

        assertThat(jobs.active(12L)).contains(expected);
        jobs.insert(id, 12L, 7L, 23L, expected.text(), null);
        jobs.dispatched(id, token);
        jobs.recover();
        assertThat(jobs.finish(id, attempt, 23L, null, null)).isTrue();
        assertThat(jobs.finish(id, attempt, null, "INTERNAL_ERROR", null)).isFalse();

        verify(jdbc)
                .update(
                        contains("INSERT INTO manual_question_jobs"),
                        eq(id),
                        eq(12L),
                        eq(7L),
                        eq(23L),
                        eq(expected.text()),
                        isNull());
        verify(jdbc).update(contains("state = 'QUEUED'"), eq(id), eq(token));
        verify(jdbc).update(contains("run_count >= 3"));
        verify(jdbc).update(contains("publish_count >= 5"));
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

        assertThat(jobs.due()).containsExactly(id, next);
    }
}
