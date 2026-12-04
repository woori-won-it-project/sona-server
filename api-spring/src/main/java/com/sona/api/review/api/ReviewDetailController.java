package com.sona.api.review.api;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.review.application.ReviewDetailSnapshot.DocumentMetadata;
import com.sona.api.review.application.ReviewQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reviews")
@RequiredArgsConstructor
@Slf4j
public class ReviewDetailController {
    private static final Duration FILE_SIZE_BUDGET = Duration.ofSeconds(1);

    private final ObjectProvider<DocumentStorage> storage;
    private final ReviewQueryService reviewQueryService;

    @Operation(summary = "본인 검수 상세 조회 (6)")
    @GetMapping("/{reviewId}")
    public ApiResponse<ReviewDetailResponse> detail(
            @Parameter(hidden = true) @LoginMember Long memberId, @PathVariable Long reviewId) {
        var snapshot = reviewQueryService.getDetailSnapshot(memberId, reviewId);
        var documents = new ArrayList<ReviewDetailResponse.DocumentItem>(
                snapshot.documents().size());
        var documentStorage = storage.getIfAvailable();
        long deadline = System.nanoTime() + FILE_SIZE_BUDGET.toNanos();
        for (var document : snapshot.documents()) {
            documents.add(new ReviewDetailResponse.DocumentItem(
                    document.documentId(),
                    document.documentType(),
                    document.filename(),
                    document.version(),
                    sizeOf(documentStorage, document, deadline)));
        }
        return ApiResponse.of(new ReviewDetailResponse(
                snapshot.reviewId(),
                snapshot.title(),
                snapshot.status(),
                snapshot.currentStep(),
                List.copyOf(documents),
                snapshot.createdAt(),
                snapshot.updatedAt(),
                snapshot.completedAt(),
                snapshot.analysisPhase(),
                snapshot.analysisFailed() ? ReviewDetailResponse.AnalysisStatus.FAILED : null,
                snapshot.activeExperiment(),
                snapshot.activeManualQuestionJob()));
    }

    private Long sizeOf(DocumentStorage documentStorage, DocumentMetadata document, long deadline) {
        long remainingMillis = Duration.ofNanos(deadline - System.nanoTime()).toMillis();
        if (documentStorage == null || remainingMillis <= 0) {
            return null;
        }
        try {
            return documentStorage
                    .head(document.s3Path(), Duration.ofMillis(remainingMillis))
                    .map(DocumentStorage.Metadata::contentLength)
                    .orElse(null);
        } catch (StorageException failure) {
            log.debug(
                    "Review document size unavailable: documentId={}, reason={}",
                    document.documentId(),
                    failure.reason());
            return null;
        }
    }
}
