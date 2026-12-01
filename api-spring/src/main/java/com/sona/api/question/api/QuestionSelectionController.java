package com.sona.api.question.api;

import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.question.application.QuestionSelectionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class QuestionSelectionController {

    private final QuestionSelectionService selection;

    @Operation(summary = "검증 질문 선택 확정 (15)", description = "미승인 질문은 pendingQuestionIds에 SELECTED 상태로 남습니다.")
    @PutMapping("/api/v1/reviews/{reviewId}/questions/selection")
    public ApiResponse<QuestionSelectionService.SelectionResult> select(
            @Parameter(hidden = true) @LoginMember Long memberId,
            @PathVariable Long reviewId,
            @Valid @RequestBody SelectionRequest request) {
        return ApiResponse.of(selection.select(memberId, reviewId, request.questionIds()));
    }

    public record SelectionRequest(@NotEmpty List<@NotNull Long> questionIds) {}
}
