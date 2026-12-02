package com.sona.api.document.api;

import com.sona.api.document.application.analysis.ReviewQuestionAnalysis;
import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reviews")
@RequiredArgsConstructor
public class ReviewQuestionAnalysisController {
    private final ObjectProvider<ReviewQuestionAnalysis> analysisProvider;

    @Operation(summary = "등록 문서 분석 및 숫자형 검증 질문·보기 생성 (9)")
    @PostMapping("/{reviewId}/analysis")
    @ResponseStatus(HttpStatus.OK)
    public ApiResponse<AnalysisCompleted> analyze(
            @Parameter(hidden = true) @LoginMember Long memberId, @PathVariable Long reviewId) {
        ReviewQuestionAnalysis analysis = analysisProvider.getIfAvailable();
        if (analysis == null) {
            throw new BusinessException(ErrorCode.AI_CALL_FAILED);
        }
        analysis.analyze(memberId, reviewId);
        return ApiResponse.of(new AnalysisCompleted(reviewId, ReviewStatus.IN_PROGRESS, ReviewStep.QUESTION_SELECT));
    }

    public record AnalysisCompleted(Long reviewId, ReviewStatus status, ReviewStep currentStep) {}
}
