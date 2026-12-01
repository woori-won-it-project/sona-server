package com.sona.api.document.application.analysis;

/**
 * 등록 문서 분석 및 검증 질문 생성 (9). 실제 구현은 {@link ReviewQuestionAnalysisService}.
 * 분석 모델이나 OPENAI_API_KEY 가 없는 환경(공용 서버 등)에서는 앱 시작은 그대로 두고, 요청 때 AI_CALL_FAILED 를 내는 구현이 등록된다.
 */
public interface ReviewQuestionAnalysis {

    ReviewQuestionAnalysisService.Result analyze(Long memberId, Long reviewId);
}
