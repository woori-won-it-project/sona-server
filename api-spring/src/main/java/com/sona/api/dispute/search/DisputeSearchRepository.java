package com.sona.api.dispute.search;

import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

final class DisputeSearchRepository {
    // Exact distances select document IDs. All eligible chunks for those IDs are used for scoring.
    private static final String RANKING_SQL = """
            WITH eligible AS MATERIALIZED (
                SELECT c.id AS chunk_id, c.dispute_case_id, d.doc_kind,
                       c.embedding <=> CAST(:embedding AS vector) AS distance
                FROM case_chunk c
                JOIN dispute_case d ON d.id = c.dispute_case_id
                WHERE d.category = '보험'
                  AND c.embedding IS NOT NULL
                  AND d.doc_kind IN ('CASE', 'STANDARD', 'DECISION')
                  AND c.chunk_type <> 'DECISION_CLAUSE'
            ),
            base_candidates AS (
                SELECT dispute_case_id
                FROM eligible
                WHERE doc_kind IN ('CASE', 'STANDARD')
                ORDER BY distance, chunk_id
                LIMIT :baseCandidates
            ),
            decision_candidates AS (
                SELECT dispute_case_id
                FROM eligible
                WHERE doc_kind = 'DECISION'
                ORDER BY distance, chunk_id
                LIMIT :decisionCandidates
            ),
            candidates AS (
                SELECT dispute_case_id FROM base_candidates
                UNION
                SELECT dispute_case_id FROM decision_candidates
            ),
            scored AS (
                SELECT e.chunk_id, e.dispute_case_id, e.distance,
                       CAST(word_similarity(:queryText, c.content) AS double precision) AS keyword
                FROM eligible e
                JOIN candidates ids ON ids.dispute_case_id = e.dispute_case_id
                JOIN case_chunk c ON c.id = e.chunk_id
            ),
            ranked AS (
                SELECT chunk_id, dispute_case_id,
                       :vectorWeight * (1 - MIN(distance) OVER (PARTITION BY dispute_case_id))
                           + :keywordWeight * MAX(keyword) OVER (PARTITION BY dispute_case_id) AS score,
                       ROW_NUMBER() OVER (
                           PARTITION BY dispute_case_id
                           ORDER BY :vectorWeight * (1 - distance) + :keywordWeight * keyword DESC, chunk_id
                       ) AS representative
                FROM scored
            )
            SELECT d.id, d.source_key, d.doc_kind, d.title, d.source_url, r.score, r.chunk_id,
                   c.content AS best_chunk_text, d.summary, d.complaint, d.dispute_issue,
                   d.decision_reason, d.consumer_warning
            FROM ranked r
            JOIN dispute_case d ON d.id = r.dispute_case_id
            JOIN case_chunk c ON c.id = r.chunk_id
            WHERE r.representative = 1
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final DisputeSearchProperties settings;

    DisputeSearchRepository(NamedParameterJdbcTemplate jdbc, DisputeSearchProperties settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    List<DisputeHit> rank(String queryText, float[] embedding) {
        var parameters = Map.of(
                "embedding", vectorLiteral(embedding),
                "queryText", queryText,
                "baseCandidates", settings.baseCandidateChunks(),
                "decisionCandidates", settings.decisionCandidateChunks(),
                "vectorWeight", settings.vectorWeight(),
                "keywordWeight", settings.keywordWeight());
        return jdbc.query(RANKING_SQL, parameters, (row, index) -> {
            var kind = DocKind.valueOf(row.getString("doc_kind"));
            return new DisputeHit(
                    row.getLong("id"),
                    kind.caseKey(row.getString("source_key")),
                    kind,
                    row.getString("title"),
                    row.getString("source_url"),
                    row.getDouble("score"),
                    row.getLong("chunk_id"),
                    row.getString("best_chunk_text"),
                    row.getString("summary"),
                    row.getString("complaint"),
                    row.getString("dispute_issue"),
                    row.getString("decision_reason"),
                    row.getString("consumer_warning"));
        });
    }

    private String vectorLiteral(float[] embedding) {
        var vector = new StringJoiner(",", "[", "]");
        for (float value : embedding) {
            vector.add(Float.toString(value));
        }
        return vector.toString();
    }
}
