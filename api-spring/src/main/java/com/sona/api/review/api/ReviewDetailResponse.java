package com.sona.api.review.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.review.domain.AnalysisPhase;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.time.LocalDateTime;
import java.util.List;

public record ReviewDetailResponse(
        Long reviewId,
        String title,
        ReviewStatus status,
        ReviewStep currentStep,
        List<DocumentItem> documents,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        LocalDateTime completedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) AnalysisPhase analysisPhase,
        @JsonInclude(JsonInclude.Include.NON_NULL) AnalysisStatus analysisStatus) {

    public enum AnalysisStatus {
        FAILED
    }

    public record DocumentItem(
            Long documentId,
            DocumentType documentType,
            String filename,
            Long version,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long fileSize) {}
}
