package com.sona.api.document.application.analysis;

import java.util.List;

public record ProductAnalysis(
        String productType,
        List<String> characteristics,
        List<String> majorCoverages,
        List<String> contractConditions,
        List<String> searchTermCandidates) {
    public ProductAnalysis {
        characteristics = List.copyOf(characteristics);
        majorCoverages = List.copyOf(majorCoverages);
        contractConditions = List.copyOf(contractConditions);
        searchTermCandidates = List.copyOf(searchTermCandidates);
    }
}
