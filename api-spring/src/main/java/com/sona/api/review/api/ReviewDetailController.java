package com.sona.api.review.api;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.review.application.ReviewQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reviews")
@RequiredArgsConstructor
public class ReviewDetailController {

    private final ObjectProvider<DocumentStorage> storage;
    private final ReviewQueryService reviewQueryService;

    @Operation(summary = "본인 검수 상세 조회 (6)")
    @GetMapping("/{reviewId}")
    public ApiResponse<ReviewDetailResponse> detail(
            @Parameter(hidden = true) @LoginMember Long memberId, @PathVariable Long reviewId) {
        var snapshot = reviewQueryService.getDetailSnapshot(memberId, reviewId);
        var documents = new ArrayList<ReviewDetailResponse.DocumentItem>(
                snapshot.documents().size());
        for (var document : snapshot.documents()) {
            documents.add(new ReviewDetailResponse.DocumentItem(
                    document.documentId(),
                    document.documentType(),
                    document.filename(),
                    document.version(),
                    sizeOf(document.s3Path())));
        }
        return ApiResponse.of(new ReviewDetailResponse(
                snapshot.reviewId(),
                snapshot.title(),
                snapshot.status(),
                snapshot.currentStep(),
                List.copyOf(documents),
                snapshot.createdAt(),
                snapshot.updatedAt(),
                snapshot.completedAt()));
    }

    private long sizeOf(String key) {
        var documents = storage.getIfAvailable();
        if (documents == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
        try {
            return documents
                    .head(key)
                    .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR))
                    .contentLength();
        } catch (StorageException failure) {
            var error = new BusinessException(ErrorCode.INTERNAL_ERROR);
            error.initCause(failure);
            throw error;
        }
    }
}
