package com.sona.api.dispute.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfEnvironmentVariable(
        named = "SONA_RAG_TEST_DB_URL",
        matches = "^jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sona_test$")
class DisputeSearchRepositoryPgTest {
    private final NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(
            new DriverManagerDataSource(System.getenv("SONA_RAG_TEST_DB_URL"), "sona_test", "sona_test"));

    @Test
    void limitsCandidateSelectionAndScoresAllEligibleChunksOfSelectedDocuments() {
        var hits = search(new DisputeSearchProperties(1, 1, 0.7, 0.3, 14, 6)).search("claim");
        assertThat(hits).extracting(DisputeHit::caseKey).containsExactly("C101", "D64812-1");

        var exampleCase = hits.getFirst();
        assertThat(exampleCase.score()).isCloseTo(1.0, within(1e-6));
        assertThat(exampleCase.bestChunkId()).isEqualTo(10012);
        assertThat(exampleCase.bestChunkText()).isEqualTo("claim\nline");
        assertThat(exampleCase.sourceUrl()).isEqualTo("https://example.invalid/c101");
        assertThat(exampleCase.summary()).isNull();
        assertThat(exampleCase.complaint()).isEqualTo("complaint");
        assertThat(exampleCase.disputeIssue()).isEqualTo("issue");
        assertThat(exampleCase.decisionReason()).isEqualTo("reason");
        assertThat(exampleCase.consumerWarning()).isEqualTo("warning");

        var decision = hits.getLast();
        assertThat(decision.bestChunkId()).isEqualTo(10031);
        assertThat(decision.score()).isCloseTo(0.56, within(1e-6));
    }

    @Test
    void preservesKindAndSourceIdentityWithDefaultCandidatePools() {
        var hits = search(new DisputeSearchProperties(50, 50, 0.7, 0.3, 14, 6)).search("claim");
        assertThat(hits).extracting(DisputeHit::caseKey).containsExactly("C101", "S20", "D64812-1", "CNone");
        var standard = hits.get(1);
        assertThat(standard.docKind()).isEqualTo(DocKind.STANDARD);
        assertThat(standard.bestChunkId()).isEqualTo(10021);
        assertThat(standard.score()).isCloseTo(1.0, within(1e-6));
        assertThat(standard.summary()).isEqualTo("standard summary");
        assertThat(standard.complaint()).isNull();
        assertThat(hits.getLast().disputeCaseId()).isEqualTo(9008L);
    }

    private DisputeSearchService search(DisputeSearchProperties settings) {
        var vector = new float[1536];
        vector[0] = 1;
        var repository = new DisputeSearchRepository(jdbc, settings);
        return new DefaultDisputeSearchService(
                query -> DisputeRanking.select(repository.rank(query, vector), settings));
    }
}
