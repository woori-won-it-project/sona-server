package com.sona.api.question.api;

import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.question.application.QuestionApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class QuestionApprovalController {

    private final QuestionApprovalService approval;

    @Operation(summary = "검증 문항 승인 (16)", description = "저장된 보기 중 최종 정답을 확정하고 남은 SELECTED 문항 ID를 반환합니다.")
    @PostMapping("/api/v1/questions/{questionId}/approve")
    public ApiResponse<QuestionApprovalService.ApprovalResult> approve(
            @Parameter(hidden = true) @LoginMember Long memberId,
            @PathVariable Long questionId,
            @Valid @RequestBody ApprovalRequest request) {
        return ApiResponse.of(approval.approve(memberId, questionId, request.correctOptionKey()));
    }

    public record ApprovalRequest(
            @Schema(allowableValues = {"A", "B", "C"}) @NotNull @Pattern(regexp = "[ABC]")
            String correctOptionKey) {}
}
