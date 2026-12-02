package com.sona.api.revision.application;

import com.sona.api.global.error.BusinessException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 수정 제안 작업 테스트용 최소 데이터 (회원·검수·설명서·질문·완료 실험)와 AI 없는 가짜 작업 (이슈 #114).
 * 저장은 revision_suggestions 에 직접 쓴다. 실제 생성·저장 흐름은 ExperimentFlowTest(mock) 가 본다.
 */
final class RevisionJobFixture {
    final JdbcTemplate jdbc;
    final long memberId;
    final long documentId;
    final long questionId;
    final long experimentId;

    RevisionJobFixture(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        memberId = jdbc.queryForObject(
                "INSERT INTO members (employee_number, name, password_hash) VALUES (?, 'rev', 'unused') RETURNING id",
                Long.class,
                "rev-" + UUID.randomUUID().toString().substring(0, 8));
        long reviewId = jdbc.queryForObject(
                "INSERT INTO reviews (member_id, current_step) VALUES (?, 'REVISION') RETURNING id",
                Long.class,
                memberId);
        documentId = jdbc.queryForObject("""
                INSERT INTO documents (review_id, document_type, original_filename, s3_path)
                VALUES (?, 'PRODUCT_GUIDE', 'guide.pdf', 'guide') RETURNING id
                """, Long.class, reviewId);
        questionId = jdbc.queryForObject(
                "INSERT INTO questions (review_id, source_type, question_text) VALUES (?, 'MANUAL', 'Q') RETURNING id",
                Long.class,
                reviewId);
        experimentId = jdbc.queryForObject(
                "INSERT INTO experiments (review_id, status) VALUES (?, 'COMPLETED') RETURNING id",
                Long.class,
                reviewId);
    }

    String state(UUID jobId) {
        return jdbc.queryForObject("SELECT state FROM revision_suggestion_jobs WHERE id = ?", String.class, jobId);
    }

    String failureCode(UUID jobId) {
        return jdbc.queryForObject(
                "SELECT failure_code FROM revision_suggestion_jobs WHERE id = ?", String.class, jobId);
    }

    int runs(UUID jobId) {
        return jdbc.queryForObject("SELECT run_count FROM revision_suggestion_jobs WHERE id = ?", Integer.class, jobId);
    }

    void expireLease(UUID jobId) {
        jdbc.update(
                "UPDATE revision_suggestion_jobs SET lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1' SECOND WHERE id = ?",
                jobId);
    }

    String suggestion() {
        return jdbc
                .query(
                        "SELECT suggested_text FROM revision_suggestions WHERE experiment_id = ? AND question_id = ?",
                        (rs, row) -> rs.getString(1),
                        experimentId,
                        questionId)
                .stream()
                .findFirst()
                .orElse(null);
    }

    int suggestionRows() {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM revision_suggestions WHERE experiment_id = ? AND question_id = ?",
                Integer.class,
                experimentId,
                questionId);
    }

    /** generate 횟수를 세고, 정해진 글을 돌려준다. before 로 실패·lease 만료 같은 상황을 끼워 넣는다 */
    final class FakeWork implements RevisionWork<String> {
        final AtomicInteger generated = new AtomicInteger();
        private final String text;
        private final Consumer<RevisionJobs.Job> before;

        FakeWork(String text, Consumer<RevisionJobs.Job> before) {
            this.text = text;
            this.before = before;
        }

        @Override
        public String generate(RevisionJobs.Job job) {
            generated.incrementAndGet();
            before.accept(job);
            return text;
        }

        @Override
        public void save(RevisionJobs.Job job, String generated) {
            int updated = jdbc.update(
                    "UPDATE revision_suggestions SET suggested_text = ? WHERE experiment_id = ? AND question_id = ?",
                    generated,
                    job.experimentId(),
                    job.questionId());
            if (updated == 0) {
                jdbc.update("""
                        INSERT INTO revision_suggestions
                            (document_id, question_id, experiment_id, original_text, suggested_text, revision_reason)
                        VALUES (?, ?, ?, '원문', ?, '이유')
                        """, documentId, job.questionId(), job.experimentId(), generated);
            }
        }
    }

    FakeWork work(String text) {
        return new FakeWork(text, job -> {});
    }

    FakeWork failing(BusinessException failure) {
        return new FakeWork("unused", job -> {
            throw failure;
        });
    }
}
