package com.sona.api.dispute.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class DisputeRankingTest {
    private static final DisputeSearchProperties SETTINGS = new DisputeSearchProperties(50, 50, 0.7, 0.3, 14, 6);

    @Test
    void keepsTheDefaultSplitWhenBothTypesHaveEnoughCandidates() {
        var selected = DisputeRanking.select(population(23, 10), SETTINGS);
        assertThat(selected).hasSize(20);
        assertThat(selected.stream().filter(hit -> hit.docKind() == DocKind.DECISION))
                .hasSize(6);
        assertThat(selected.stream().filter(hit -> hit.docKind() != DocKind.DECISION))
                .hasSize(14);
        assertThat(selected.getFirst().docKind()).isEqualTo(DocKind.DECISION);
    }

    @Test
    void backfillsEachDirectionInScoreOrderAndReturnsShortListsWhenNecessary() {
        var scarceDecisions = DisputeRanking.select(population(20, 2), SETTINGS);
        assertThat(scarceDecisions).hasSize(20);
        assertThat(scarceDecisions.stream().filter(hit -> hit.docKind() != DocKind.DECISION))
                .hasSize(18);
        assertThat(scarceDecisions).noneMatch(hit -> hit.disputeCaseId() == 19);

        var scarceBase = DisputeRanking.select(population(2, 19), SETTINGS);
        assertThat(scarceBase).hasSize(20);
        assertThat(scarceBase.stream().filter(hit -> hit.docKind() == DocKind.DECISION))
                .hasSize(18);
        assertThat(DisputeRanking.select(population(3, 2), SETTINGS)).hasSize(5);
        assertThat(DisputeRanking.select(List.of(), SETTINGS)).isEmpty();
    }

    @Test
    void sortsTiesByRepresentativeAndDeduplicatesByDocumentId() {
        var later = hit(2, 30, DocKind.CASE, 0.8);
        var first = hit(3, 15, DocKind.DECISION, 0.8);
        var duplicate = hit(3, 16, DocKind.DECISION, 0.8);
        assertThat(DisputeRanking.select(List.of(later, duplicate, first), SETTINGS))
                .containsExactly(first, later);
    }

    @Test
    void checksPositiveCandidateCountsWeightsAndMaximumTotal() {
        assertThatThrownBy(() -> new DisputeSearchProperties(0, 50, 0.7, 0.3, 14, 6))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisputeSearchProperties(50, 50, 0.7, 0.4, 14, 6))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisputeSearchProperties(50, 50, 0.7, 0.3, 15, 6))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private List<DisputeHit> population(int baseCount, int decisionCount) {
        var hits = new ArrayList<DisputeHit>();
        IntStream.rangeClosed(1, baseCount)
                .forEach(index -> hits.add(hit(index, index, DocKind.CASE, 0.7 - index / 100.0)));
        IntStream.rangeClosed(1, decisionCount)
                .forEach(index -> hits.add(hit(100L + index, 100L + index, DocKind.DECISION, 1 - index / 100.0)));
        return hits;
    }

    private DisputeHit hit(long id, long chunkId, DocKind kind, double score) {
        return new DisputeHit(
                id,
                kind.caseKey(Long.toString(id)),
                kind,
                "fixture",
                "https://example.invalid/",
                score,
                chunkId,
                "evidence",
                null,
                null,
                null,
                null,
                null);
    }
}
