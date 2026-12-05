package com.sona.api.experiment.application;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 실험 행의 실행 lease·발행 칸 (이슈 #187). 수정 제안 작업 표(RevisionJobs, #114)와 같은 규칙을 실험 행에 둔다.
 *
 * <p>RUNNING 실험의 세 상태:
 *
 * <ul>
 *   <li>발행 대기: run_attempt 없음, dispatch_after 가 지남 → Dispatch 가 큐에 넣는다
 *   <li>큐에 있음: run_attempt 없음, dispatch_after = 넣은 때 + 15분 (그때까지 아무도 안 가져가면 다시 넣는다)
 *   <li>실행 중: run_attempt 있음, lease_expires_at 을 실행 서버가 늘린다. 지나면 복구가 다시 발행하거나 FAILED
 * </ul>
 *
 * 모든 변경은 조건부 UPDATE 한 번이라 서버 여러 대가 동시에 불러도 한 쪽만 성공한다.
 */
@Component
public class ExperimentRuns {

    static final Duration LEASE = Duration.ofMinutes(2);

    private final JdbcTemplate jdbc;

    public ExperimentRuns(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 큐에 넣어야 하는 실험 (최대 32건) */
    public List<Long> dueForDispatch() {
        return jdbc.queryForList("""
                SELECT id FROM experiments
                WHERE status = 'RUNNING' AND run_attempt IS NULL AND dispatch_after <= CURRENT_TIMESTAMP
                ORDER BY dispatch_after, id LIMIT 32
                """, Long.class);
    }

    /** 발행을 맡는다. 30초 안에 결과를 못 적으면(서버가 꺼지면) 다른 서버가 다시 맡는다 */
    public boolean claimDispatch(long experimentId, UUID token) {
        return jdbc.update("""
                UPDATE experiments SET publish_token = ?, publish_count = publish_count + 1,
                    dispatch_after = CURRENT_TIMESTAMP + INTERVAL '30' SECOND
                WHERE id = ? AND status = 'RUNNING' AND run_attempt IS NULL AND dispatch_after <= CURRENT_TIMESTAMP
                """, token, experimentId) == 1;
    }

    /** 발행 결과. 큐에 닿았으면 15분 뒤까지 다시 넣지 않고, 실패면 5~60초 뒤 다시 */
    public void settleDispatch(long experimentId, UUID token, boolean routed) {
        if (routed) {
            jdbc.update("""
                    UPDATE experiments SET publish_token = NULL, publish_count = 0,
                        dispatch_after = CURRENT_TIMESTAMP + INTERVAL '15' MINUTE
                    WHERE id = ? AND publish_token = ? AND status = 'RUNNING' AND run_attempt IS NULL
                    """, experimentId, token);
        } else {
            jdbc.update("""
                    UPDATE experiments SET publish_token = NULL,
                        dispatch_after = CURRENT_TIMESTAMP + CASE
                            WHEN publish_count = 1 THEN INTERVAL '5' SECOND
                            WHEN publish_count = 2 THEN INTERVAL '10' SECOND
                            WHEN publish_count = 3 THEN INTERVAL '20' SECOND
                            WHEN publish_count = 4 THEN INTERVAL '40' SECOND
                            ELSE INTERVAL '60' SECOND END
                    WHERE id = ? AND publish_token = ? AND status = 'RUNNING' AND run_attempt IS NULL
                    """, experimentId, token);
        }
    }

    /**
     * 실행을 맡는다(claim). 아직 아무도 맡지 않은 RUNNING 실험일 때만 성공한다. 같은 메시지가 두 번 오거나 두 서버가 동시에 받아도 한 번만
     * 성공한다. lease 2분으로 시작
     */
    public boolean claimRun(long experimentId, UUID attempt, String owner) {
        return jdbc.update("""
                UPDATE experiments SET run_attempt = ?, run_owner = ?, run_count = run_count + 1,
                    publish_token = NULL, lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '2' MINUTE
                WHERE id = ? AND status = 'RUNNING' AND run_attempt IS NULL
                """, attempt, owner, experimentId) == 1;
    }

    /** 실행 상한: 처음 lease 에서 maxRun 만큼. 이 시각이 지나면 lease 를 더 늘리지 않는다 */
    public OffsetDateTime deadline(long experimentId, UUID attempt, Duration maxRun) {
        return jdbc.queryForObject(
                        "SELECT lease_expires_at FROM experiments WHERE id = ? AND run_attempt = ?",
                        OffsetDateTime.class,
                        experimentId,
                        attempt)
                .minus(LEASE)
                .plus(maxRun);
    }

    /** lease 를 2분 늘린다 (상한까지). 이미 끝났거나 다른 실행이 맡았거나 lease 가 지났으면 false */
    public boolean renew(long experimentId, UUID attempt, OffsetDateTime deadline) {
        return jdbc.update("""
                UPDATE experiments SET lease_expires_at =
                    LEAST(CURRENT_TIMESTAMP + INTERVAL '2' MINUTE, CAST(? AS TIMESTAMP WITH TIME ZONE))
                WHERE id = ? AND run_attempt = ? AND status = 'RUNNING'
                  AND lease_expires_at > CURRENT_TIMESTAMP
                  AND CURRENT_TIMESTAMP < CAST(? AS TIMESTAMP WITH TIME ZONE)
                """, deadline, experimentId, attempt, deadline) == 1;
    }

    /**
     * 이번 실행이 아직 실험을 맡고 있는지 확인하고, 트랜잭션이 끝날 때까지 행을 잠근다(fencing). 저장·완료·실패 트랜잭션 맨 앞에서 부른다.
     * 잠근 동안 복구 작업은 이 행을 바꾸지 못하므로, 확인과 저장 사이에 다른 실행으로 넘어가지 않는다
     */
    public boolean holds(long experimentId, UUID attempt) {
        return jdbc.update("""
                UPDATE experiments SET run_attempt = run_attempt
                WHERE id = ? AND run_attempt = ? AND status = 'RUNNING'
                """, experimentId, attempt) == 1;
    }

    /** 끝난 실행의 lease 를 지운다 (run_attempt 는 기록으로 남긴다) */
    public void clearLease(long experimentId) {
        jdbc.update("UPDATE experiments SET lease_expires_at = NULL WHERE id = ?", experimentId);
    }

    /** 이번 실행을 끝내지 못하고 놓는다(종료·DB 오류). 다음 복구 때 바로 다시 발행되거나 횟수를 다 썼으면 FAILED */
    public boolean release(long experimentId, UUID attempt) {
        return jdbc.update("""
                UPDATE experiments SET lease_expires_at = CURRENT_TIMESTAMP
                WHERE id = ? AND run_attempt = ? AND status = 'RUNNING'
                """, experimentId, attempt) == 1;
    }

    /** lease 가 지난 실행 중 실험 (최대 32건) */
    public List<Expired> expired() {
        return jdbc.query(
                """
                SELECT id, run_attempt, run_count, run_owner FROM experiments
                WHERE status = 'RUNNING' AND run_attempt IS NOT NULL AND lease_expires_at <= CURRENT_TIMESTAMP
                ORDER BY lease_expires_at, id LIMIT 32
                """,
                (rs, row) -> new Expired(rs.getLong(1), rs.getObject(2, UUID.class), rs.getInt(3), rs.getString(4)));
    }

    /** lease 가 지난 실행을 놓고 바로 다시 발행되게 한다. 그 사이 다른 서버가 먼저 처리했으면 false */
    public boolean requeue(Expired run) {
        return jdbc.update("""
                UPDATE experiments SET run_attempt = NULL, run_owner = NULL, lease_expires_at = NULL,
                    publish_token = NULL, publish_count = 0, dispatch_after = CURRENT_TIMESTAMP
                WHERE id = ? AND run_attempt = ? AND status = 'RUNNING' AND lease_expires_at <= CURRENT_TIMESTAMP
                """, run.id(), run.attempt()) == 1;
    }

    /** lease 가 지난 실행을 실패로 정리하기 전에 맡는다 (같은 트랜잭션에서 FAILED 저장). 다른 서버가 먼저 처리했으면 false */
    public boolean claimExhausted(Expired run) {
        return jdbc.update("""
                UPDATE experiments SET lease_expires_at = NULL
                WHERE id = ? AND run_attempt = ? AND status = 'RUNNING' AND lease_expires_at <= CURRENT_TIMESTAMP
                """, run.id(), run.attempt()) == 1;
    }

    public record Expired(long id, UUID attempt, int runs, String owner) {}
}
