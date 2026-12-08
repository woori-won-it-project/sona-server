package com.sona.api.revision.api;

import com.sona.api.experiment.api.ExperimentReportResponse.Causes;
import com.sona.api.experiment.application.ReportCalculator.Level;
import com.sona.api.revision.domain.ChangeType;
import com.sona.api.revision.domain.RevisionJobState;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 문항 하나의 수정 제안 (이슈 #56). 바꾸기 전/후 비교 표시는 프론트가 source.text 와 suggestion.text 로 계산한다.
 *
 * @param source 고칠 근거 문장. 설명서에서 찾지 못하면 null
 * @param suggestion 저장된 제안. 아직 만들지 않았으면 null
 * @param generation 이 문항의 최근 만들기 작업 (이슈 #114). 한 번도 요청하지 않았으면 null
 */
public record RevisionDetailResponse(
        Long experimentId,
        Long questionId,
        int number,
        String title,
        String questionText,
        String correctAnswer,
        Level level,
        double accuracy,
        Causes causes,
        Misread misread,
        int personaCount,
        boolean warningAllowed,
        Source source,
        Suggestion suggestion,
        Generation generation) {

    /**
     * 가장 많이 고른 오답 (수정 제안 진단용). 아무도 틀리지 않았으면 detail 의 misread 는 null
     *
     * @param option 보기 글
     * @param count 그 보기를 고른 사람 수
     */
    public record Misread(String option, int count) {}

    /**
     * @param page 근거 문장이 있는 설명서 쪽. 찾지 못하면 null
     * @param readCount 근거 문장을 읽은 사람 수. 기록이 없는 예전 실험이면 null
     * @param before 바로 앞 문장 (참고용, 없으면 빈 글)
     * @param after 바로 뒤 문장 (참고용, 없으면 빈 글)
     */
    public record Source(
            Long documentId,
            String filename,
            Long version,
            Integer page,
            String text,
            boolean aside,
            Integer readCount,
            String before,
            String after) {}

    /**
     * @param originalText 제안을 만들 때의 원문
     * @param text 고친 문장
     * @param changeType 주된 수정 종류. 예전 제안이면 null
     * @param changes 바꾼 점 한 줄씩
     */
    public record Suggestion(
            Long suggestionId,
            String originalText,
            String text,
            String reason,
            ChangeType changeType,
            List<String> changes,
            LocalDateTime createdAt) {}

    /**
     * 수정 제안 만들기 작업 (이슈 #114). 프론트는 status 가 SUCCEEDED·FAILED 가 될 때까지 상세를 폴링한다.
     *
     * @param status PENDING·QUEUED·RUNNING = 만드는 중, SUCCEEDED = suggestion 에 새 제안, FAILED = 실패 (이전 제안은 그대로)
     * @param failureCode FAILED 일 때 이유: REVISION_GENERATION_FAILED(검사 3번 실패)·AI_CALL_FAILED·REVISION_SOURCE_UNAVAILABLE·
     *     RECOVERY_EXHAUSTED(실행이 3번 끊김)·INTERRUPTED(서버 재시작)·INTERNAL_ERROR. 아니면 null
     */
    public record Generation(UUID jobId, RevisionJobState status, String failureCode) {}
}
