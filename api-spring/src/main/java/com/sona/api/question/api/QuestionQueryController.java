package com.sona.api.question.api;

import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.question.application.QuestionQueryService;
import com.sona.api.question.application.QuestionQueryService.Detail;
import com.sona.api.question.application.QuestionQueryService.Item;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class QuestionQueryController {
    private final QuestionQueryService questions;

    @Operation(summary = "검증 질문 목록 조회 (10)")
    @GetMapping("/reviews/{reviewId}/questions")
    public ApiResponse<List<Item>> list(
            @Parameter(hidden = true) @LoginMember Long memberId, @PathVariable Long reviewId) {
        return ApiResponse.of(questions.list(memberId, reviewId));
    }

    @Operation(summary = "검증 질문 상세 및 근거 조회 (11)")
    @GetMapping("/questions/{questionId}")
    public ApiResponse<Detail> detail(
            @Parameter(hidden = true) @LoginMember Long memberId, @PathVariable Long questionId) {
        return ApiResponse.of(questions.detail(memberId, questionId));
    }
}
