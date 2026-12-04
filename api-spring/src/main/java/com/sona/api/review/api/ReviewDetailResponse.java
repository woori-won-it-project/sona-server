package com.sona.api.review.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.application.ActiveExperimentQuery.ActiveExperiment;
import com.sona.api.question.application.ManualQuestionJobService.ActiveJob;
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
        @JsonInclude(JsonInclude.Include.NON_NULL) AnalysisStatus analysisStatus,
        // 끝나지 않은 실험·직접 작성 질문 작업. 없으면 null 로 보낸다
        @JsonInclude(JsonInclude.Include.ALWAYS) ActiveExperiment activeExperiment,
        @JsonInclude(JsonInclude.Include.ALWAYS) ActiveJob activeManualQuestionJob) {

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
