package com.sona.api.dispute.search;

public record DisputeHit(
        long disputeCaseId,
        String caseKey,
        DocKind docKind,
        String title,
        String sourceUrl,
        double score,
        long bestChunkId,
        String bestChunkText,
        String summary,
        String complaint,
        String disputeIssue,
        String decisionReason,
        String consumerWarning) {}
