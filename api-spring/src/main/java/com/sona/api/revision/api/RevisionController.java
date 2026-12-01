package com.sona.api.revision.api;

import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.revision.application.RevisionSuggestionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "8. 수정 제안", description = "09 설명문 수정: 문항별 AI 수정 제안 조회 · 생성")
@RestController
@RequestMapping("/api/v1/experiments/{experimentId}")
@RequiredArgsConstructor
public class RevisionController {

    private final RevisionSuggestionService revisionSuggestionService;

    @Operation(summary = "수정 제안 문항 목록", description = "완료된 실험의 문항과 제안 상태. 끝나지 않은 실험은 REPORT_NOT_READY")
    @GetMapping("/revisions")
    public ApiResponse<RevisionListResponse> list(@LoginMember Long memberId, @PathVariable Long experimentId) {
        return ApiResponse.of(revisionSuggestionService.list(memberId, experimentId));
    }

    @Operation(summary = "문항 수정 제안 조회", description = "고칠 근거 문장과 저장된 제안. 제안이 없으면 suggestion 이 null")
    @GetMapping("/questions/{questionId}/revision")
    public ApiResponse<RevisionDetailResponse> detail(
            @LoginMember Long memberId, @PathVariable Long experimentId, @PathVariable Long questionId) {
        return ApiResponse.of(revisionSuggestionService.detail(memberId, experimentId, questionId));
    }

    @Operation(
            summary = "문항 수정 제안 만들기",
            description = "AI 로 만들고 코드로 검사해 저장한다 (다시 부르면 새 제안으로 바꾼다). 원본 문서는 바뀌지 않는다. "
                    + "근거 문장이 없으면 REVISION_SOURCE_UNAVAILABLE, 검사를 3번 통과하지 못하면 REVISION_GENERATION_FAILED")
    @PostMapping("/questions/{questionId}/revision")
    public ApiResponse<RevisionDetailResponse> generate(
            @LoginMember Long memberId, @PathVariable Long experimentId, @PathVariable Long questionId) {
        return ApiResponse.of(revisionSuggestionService.generate(memberId, experimentId, questionId));
    }
}
