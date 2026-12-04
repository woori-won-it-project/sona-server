package com.sona.api.revision.api;

import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.revision.application.RevisionSuggestionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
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

    @Operation(
            summary = "문항 수정 제안 일괄 접수",
            description = "처음 만드는 문항은 questionId만 전송한다. 실패 재시도는 상세 GET에서 확인한 최신 FAILED jobId를 "
                    + "failedJobId로 전송한다. 저장 제안과 진행 작업은 보호하며 문항별 접수 결과를 반환한다.")
    @PostMapping("/revisions/bulk")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<RevisionBulkResponse> generateBulk(
            @LoginMember Long memberId,
            @PathVariable Long experimentId,
            @Valid @RequestBody RevisionBulkRequest request) {
        return ApiResponse.of(revisionSuggestionService.submitBulk(memberId, experimentId, request));
    }

    @Operation(summary = "문항 수정 제안 조회", description = "고칠 근거 문장과 저장된 제안. 제안이 없으면 suggestion 이 null")
    @GetMapping("/questions/{questionId}/revision")
    public ApiResponse<RevisionDetailResponse> detail(
            @LoginMember Long memberId, @PathVariable Long experimentId, @PathVariable Long questionId) {
        return ApiResponse.of(revisionSuggestionService.detail(memberId, experimentId, questionId));
    }

    @Operation(
            summary = "문항 수정 제안 만들기 (비동기)",
            description =
                    "작업을 접수하고 202 + jobId 를 준다 (이슈 #114). 결과는 상세 GET 의 generation.status 가 SUCCEEDED·FAILED 가 될 때까지 "
                            + "폴링한다. 다시 부르면 새 제안으로 바꾼다. 같은 문항에 진행 중 작업이 있으면 그 작업을 돌려준다. 원본 문서는 바뀌지 않는다. "
                            + "근거 문장이 없으면 바로 REVISION_SOURCE_UNAVAILABLE")
    @PostMapping("/questions/{questionId}/revision")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<RevisionJobResponse> generate(
            @LoginMember Long memberId, @PathVariable Long experimentId, @PathVariable Long questionId) {
        return ApiResponse.of(revisionSuggestionService.submit(memberId, experimentId, questionId));
    }
}
