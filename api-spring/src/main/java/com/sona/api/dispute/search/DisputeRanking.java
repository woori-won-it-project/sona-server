package com.sona.api.dispute.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

final class DisputeRanking {
    private static final Comparator<DisputeHit> ORDER =
            Comparator.comparingDouble(DisputeHit::score).reversed().thenComparingLong(DisputeHit::bestChunkId);

    private DisputeRanking() {}

    static List<DisputeHit> select(List<DisputeHit> candidates, DisputeSearchProperties settings) {
        var ids = new HashSet<Long>();
        var ranked = candidates.stream()
                .sorted(ORDER)
                .filter(hit -> ids.add(hit.disputeCaseId()))
                .toList();
        int limit = settings.baseLimit() + settings.decisionLimit();
        var selected = new ArrayList<DisputeHit>(limit);
        var overflow = new ArrayList<DisputeHit>();
        int baseRemaining = settings.baseLimit();
        int decisionRemaining = settings.decisionLimit();
        for (DisputeHit hit : ranked) {
            if (hit.docKind() == DocKind.DECISION && decisionRemaining > 0) {
                selected.add(hit);
                decisionRemaining--;
            } else if (hit.docKind() != DocKind.DECISION && baseRemaining > 0) {
                selected.add(hit);
                baseRemaining--;
            } else {
                overflow.add(hit);
            }
        }
        selected.addAll(overflow.subList(0, Math.min(limit - selected.size(), overflow.size())));
        selected.sort(ORDER);
        return List.copyOf(selected);
    }
}
