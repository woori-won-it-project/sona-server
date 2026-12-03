package com.sona.api.global.error;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

/**
 * 에러 코드 목록 (api.md 12장). 프론트는 code 로 분기하고, message 는 화면에 그대로 띄워도 된다.
 */
@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    // 공통
    INVALID_INPUT(HttpStatus.BAD_REQUEST, "입력값을 확인해 주세요."),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "로그인 정보가 유효하지 않거나 만료되었습니다."),
    NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 자원을 찾을 수 없습니다."),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 오류가 발생했습니다. 잠시 후 다시 시도해 주세요."),
    AI_CALL_FAILED(HttpStatus.BAD_GATEWAY, "AI 처리 중 오류가 발생했습니다. 다시 시도해 주세요."),

    // 로그인
    LOGIN_FAILED(HttpStatus.UNAUTHORIZED, "사번 또는 비밀번호가 올바르지 않습니다."),
    INVALID_CSRF_TOKEN(HttpStatus.FORBIDDEN, "CSRF Token이 유효하지 않습니다."),

    // 검수 상태
    INVALID_REVIEW_STATUS(HttpStatus.CONFLICT, "지금 단계에서는 할 수 없는 작업입니다."),
    REVIEW_PROCESSING(HttpStatus.CONFLICT, "분석 또는 실험이 진행 중입니다."),
    REVIEW_LOCKED(HttpStatus.CONFLICT, "첫 실험 이후에는 질문, 기준답안, 페르소나를 바꿀 수 없습니다."),

    // 문서
    REVIEW_ANALYSIS_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "문서 분석 요청이 많습니다. 잠시 후 다시 시도해 주세요."),
    STORAGE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "문서 저장소가 설정되지 않아 이 작업을 할 수 없습니다. 관리자에게 문의해 주세요."),
    FILE_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "파일은 50MB 이하만 올릴 수 있습니다."),
    INVALID_FILE_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "PDF 파일만 올릴 수 있습니다."),
    ONLY_PRODUCT_GUIDE_ALLOWED(HttpStatus.CONFLICT, "첫 실험 이후에는 상품설명서만 다시 올릴 수 있습니다."),
    REQUIRED_DOCUMENT_MISSING(HttpStatus.CONFLICT, "보험약관과 상품설명서를 모두 올려 주세요."),
    DOCUMENT_SLOT_MISMATCH(
            HttpStatus.BAD_REQUEST, "보험약관 칸에는 이름에 '약관'이 들어간 파일을, 상품설명서 칸에는 '설명서'·'요약서'가 들어간 파일을 올려 주세요."),
    DOCUMENT_PRODUCT_MISMATCH(HttpStatus.BAD_REQUEST, "보험약관과 상품설명서가 같은 상품인지 확인해 주세요."),

    // 질문 · 기준답안
    INVALID_QUESTION_STATUS(HttpStatus.CONFLICT, "선택된 질문만 기준답안을 수정할 수 있습니다."),
    QUESTION_VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_ENTITY, "약관을 근거로 하나의 숫자로 답할 수 있도록 단위와 기준이 명확한 질문을 입력해 주세요."),
    QUESTION_VALIDATION_WARNING(HttpStatus.CONFLICT, "유사하거나 모호한 문항입니다. 질문을 수정해 주세요."),
    QUESTION_CORRECTION_CONFIRMATION_REQUIRED(HttpStatus.CONFLICT, "교정 제안을 확인한 뒤 저장해 주세요."),
    QUESTION_VALIDATION_CONTEXT_UNAVAILABLE(HttpStatus.CONFLICT, "검증에 필요한 약관 자료를 확인할 수 없습니다."),
    QUESTION_VALIDATION_CONFLICT(HttpStatus.CONFLICT, "검수, 질문 또는 약관이 변경되었습니다. 최신 내용을 확인해 주세요."),
    REFERENCE_ANSWER_EMPTY(HttpStatus.CONFLICT, "답안을 선택한 뒤 승인해 주세요."),
    QUESTION_NOT_APPROVED(HttpStatus.CONFLICT, "아직 승인하지 않은 질문이 있어요."),

    // 페르소나 · 실험
    PERSONA_NOT_SELECTED(HttpStatus.CONFLICT, "실험에 참여할 페르소나를 선택해 주세요."),
    INITIAL_EXPERIMENT_EXISTS(HttpStatus.CONFLICT, "첫 실험은 이미 진행했습니다."),
    NEW_DOCUMENT_REQUIRED(HttpStatus.CONFLICT, "재실험하려면 수정한 상품설명서를 먼저 올려 주세요."),
    INVALID_PARENT_EXPERIMENT(HttpStatus.CONFLICT, "비교 기준이 될 실험이 올바르지 않습니다."),

    // 리포트 · 수정 제안 · 비교
    REPORT_NOT_READY(HttpStatus.CONFLICT, "실험이 끝나야 리포트를 볼 수 있어요."),
    SUGGESTION_ALREADY_EXISTS(HttpStatus.CONFLICT, "이 질문의 수정 제안이 이미 있습니다."),
    REVISION_SOURCE_UNAVAILABLE(HttpStatus.CONFLICT, "설명서에서 이 문항의 근거 문장을 찾지 못해 수정 제안을 만들 수 없어요."),
    REVISION_GENERATION_FAILED(HttpStatus.BAD_GATEWAY, "수정 제안을 만들지 못했어요. 잠시 뒤 다시 시도해 주세요."),
    COMPARISON_NOT_AVAILABLE(HttpStatus.CONFLICT, "재실험 결과가 있어야 비교할 수 있습니다.");

    private final HttpStatus status;
    private final String message;
}
