package com.sona.api.dispute.search;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("sona.dispute-search")
record DisputeSearchProperties(
        int baseCandidateChunks,
        int decisionCandidateChunks,
        double vectorWeight,
        double keywordWeight,
        int baseLimit,
        int decisionLimit) {
    DisputeSearchProperties {
        if (baseCandidateChunks < 1
                || decisionCandidateChunks < 1
                || !Double.isFinite(vectorWeight)
                || !Double.isFinite(keywordWeight)
                || vectorWeight < 0
                || keywordWeight < 0
                || Math.abs(vectorWeight + keywordWeight - 1) > 1e-9
                || baseLimit < 0
                || decisionLimit < 0
                || (long) baseLimit + decisionLimit < 1
                || (long) baseLimit + decisionLimit > 20) {
            throw new IllegalArgumentException("Invalid dispute search ranking settings");
        }
    }
}
