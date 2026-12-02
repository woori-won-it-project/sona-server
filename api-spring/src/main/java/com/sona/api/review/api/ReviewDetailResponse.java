package com.sona.api.review.api;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.sona.api.document.domain.DocumentType;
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
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss") LocalDateTime createdAt,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss") LocalDateTime updatedAt,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss") LocalDateTime completedAt) {

    public record DocumentItem(
            Long documentId,
            DocumentType documentType,
            String filename,
            Long version,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long fileSize) {}
}
