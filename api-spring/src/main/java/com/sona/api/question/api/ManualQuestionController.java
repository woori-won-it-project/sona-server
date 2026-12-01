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
    public ApiResponse<CreatedQuestion> create(
            @Parameter(hidden = true) @LoginMember Long memberId,
            @PathVariable Long reviewId,
            @Parameter(description = "호환용 파라미터입니다. 규칙 기반 질문 검증은 AI 교정 문장을 생성하지 않습니다.")
                    @RequestParam(defaultValue = "false")
                    boolean suggestCorrection,
            @Parameter(description = "유사 문항 또는 모호한 표현의 경고를 확인한 뒤 재요청할 때 true로 설정합니다.")
                    @RequestParam(defaultValue = "false")
                    boolean confirmWarnings,
            @RequestBody Input request) {
        var question = questions.create(memberId, reviewId, request.text(), suggestCorrection, confirmWarnings);
        return ApiResponse.of(new CreatedQuestion(question.getId()));
    }

    @Operation(summary = "직접 작성 숫자형 3지선다 검증 질문 수정 (13)")
    @PatchMapping("/questions/{questionId}")
    public ApiResponse<Item> update(
            @Parameter(hidden = true) @LoginMember Long memberId,
            @PathVariable Long questionId,
            @Parameter(description = "호환용 파라미터입니다. 규칙 기반 질문 검증은 AI 교정 문장을 생성하지 않습니다.")
                    @RequestParam(defaultValue = "false")
                    boolean suggestCorrection,
            @Parameter(description = "유사 문항 또는 모호한 표현의 경고를 확인한 뒤 재요청할 때 true로 설정합니다.")
                    @RequestParam(defaultValue = "false")
                    boolean confirmWarnings,
            @RequestBody Input request) {
        return ApiResponse.of(questionQuery.item(
                memberId, questions.update(memberId, questionId, request.text(), suggestCorrection, confirmWarnings)));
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
        String message = validationMessage(code, details);
        var response =
                message == null ? ErrorResponse.of(code, details) : new ErrorResponse(code.name(), message, details);
        return ResponseEntity.status(code.getStatus()).body(response);
    }

    private String validationMessage(ErrorCode code, java.util.Map<String, Object> details) {
        if (code == ErrorCode.QUESTION_VALIDATION_WARNING) {
            return code.getMessage();
        }
        if (code != ErrorCode.QUESTION_VALIDATION_FAILED || details == null) {
            return null;
        }
        return switch (String.valueOf(details.get("reason"))) {
            case "PRODUCT_UNRELATED" -> "등록한 보험상품의 약관과 관련된 질문만 입력해 주세요.";
            case "DUPLICATE_QUESTION" -> "이미 등록된 질문입니다. 기존 질문을 확인해 주세요.";
            case "QUESTION_TOO_LONG" -> "질문은 150자 이내로 작성해 주세요.";
            case "EMPTY_QUESTION" -> "질문을 입력해 주세요.";
            case "MEANINGLESS_INPUT" -> "의미 있는 질문을 입력해 주세요.";
            case "INSTRUCTION_LIKE_INPUT" -> "질문과 무관한 지시문이나 응답 조작 문구는 입력할 수 없습니다.";
            case "YES_NO_ANSWER" -> "예/아니요가 아닌 숫자형 질문을 입력해 주세요.";
            case "DESCRIPTIVE_ANSWER" -> "설명이나 방법이 아닌 하나의 숫자로 답할 질문을 입력해 주세요.";
            case "SUBJECTIVE_QUESTION" -> "개인 판단이 아닌 약관의 객관적 숫자로 답할 질문을 입력해 주세요.";
            case "MULTIPLE_NUMERIC_ANSWERS" -> "한 문항에서 하나의 숫자만 묻도록 나눠 작성해 주세요.";
            default -> ErrorCode.QUESTION_VALIDATION_FAILED.getMessage();
        };
    }

    @ExceptionHandler(InvalidQuestionStatus.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ErrorResponse invalidQuestionStatus() {
        return new ErrorResponse(ErrorCode.INVALID_QUESTION_STATUS.name(), "허용되지 않는 질문 출처 또는 상태입니다.", null);
    }

    public record CreatedQuestion(Long questionId) {}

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
