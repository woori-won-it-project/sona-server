package com.sona.api.question.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.error.ErrorResponse;
import com.sona.api.global.response.ApiResponse;
import com.sona.api.global.response.MessageResponse;
import com.sona.api.question.application.ManualQuestionService;
import com.sona.api.question.application.ManualQuestionService.InvalidQuestionStatus;
import com.sona.api.question.application.QuestionQueryService;
import com.sona.api.question.application.QuestionQueryService.Item;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ManualQuestionController {
    private final ManualQuestionService questions;
    private final QuestionQueryService questionQuery;

    @Operation(summary = "숫자형 3지선다 검증 질문 직접 작성 (12)")
    @PostMapping("/reviews/{reviewId}/questions")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Item> create(
            @Parameter(hidden = true) @LoginMember Long memberId,
            @PathVariable Long reviewId,
            @Parameter(description = "true이면 검증을 통과한 문장의 안전한 표기 교정을 제안합니다. 제안 시 409를 반환하고 저장하지 않습니다.")
                    @RequestParam(defaultValue = "false")
                    boolean suggestCorrection,
            @RequestBody Input request) {
        return ApiResponse.of(
                questionQuery.item(memberId, questions.create(memberId, reviewId, request.text(), suggestCorrection)));
    }

    @Operation(summary = "직접 작성 숫자형 3지선다 검증 질문 수정 (13)")
    @PatchMapping("/questions/{questionId}")
    public ApiResponse<Item> update(
            @Parameter(hidden = true) @LoginMember Long memberId,
            @PathVariable Long questionId,
            @Parameter(description = "true이면 검증을 통과한 문장의 안전한 표기 교정을 제안합니다. 제안 시 409를 반환하고 저장하지 않습니다.")
                    @RequestParam(defaultValue = "false")
                    boolean suggestCorrection,
            @RequestBody Input request) {
        return ApiResponse.of(questionQuery.item(
                memberId, questions.update(memberId, questionId, request.text(), suggestCorrection)));
    }

    @Operation(summary = "직접 작성 검증 질문 삭제 (14)")
    @DeleteMapping("/questions/{questionId}")
    public MessageResponse delete(@Parameter(hidden = true) @LoginMember Long memberId, @PathVariable Long questionId) {
        questions.delete(memberId, questionId);
        return MessageResponse.of("질문이 삭제되었습니다.");
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ErrorResponse> businessError(BusinessException error) {
        var code = error.getErrorCode();
        var details = error.getDetails();
        var response = code == ErrorCode.QUESTION_VALIDATION_FAILED
                        && details != null
                        && "PRODUCT_UNRELATED".equals(details.get("reason"))
                ? new ErrorResponse(code.name(), "등록한 보험상품의 약관과 관련된 질문만 입력해 주세요.", details)
                : ErrorResponse.of(code, details);
        return ResponseEntity.status(code.getStatus()).body(response);
    }

    @ExceptionHandler(InvalidQuestionStatus.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ErrorResponse invalidQuestionStatus() {
        return new ErrorResponse(ErrorCode.INVALID_QUESTION_STATUS.name(), "허용되지 않는 질문 출처 또는 상태입니다.", null);
    }

    public record Input(
            @Schema(
                    type = "string",
                    requiredMode = Schema.RequiredMode.REQUIRED,
                    description = "약관을 근거로 단위와 기준이 명확한 하나의 숫자를 묻습니다.",
                    example = "청약 철회 접수일부터 이미 납입한 보험료는 며칠(영업일 기준) 이내에 반환되나요?")
            JsonNode questionText) {
        private String text() {
            if (questionText == null
                    || !questionText.isTextual()
                    || questionText.textValue().isBlank()) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
            return questionText.textValue().strip();
        }
    }
}
