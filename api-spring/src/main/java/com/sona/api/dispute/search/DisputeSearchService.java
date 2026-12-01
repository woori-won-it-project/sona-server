package com.sona.api.dispute.search;

import java.util.List;

@FunctionalInterface
public interface DisputeSearchService {
    List<DisputeHit> search(String queryText);
}
