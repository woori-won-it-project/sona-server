package com.sona.api.revision.api;

import com.sona.api.experiment.application.ReportCalculator.Level;
import com.sona.api.revision.domain.ChangeType;
import com.sona.api.revision.domain.RevisionJobState;
import java.util.List;

/** 09 수정 제안 화면의 문항 목록 (이슈 #56) */
public record RevisionListResponse(Long experimentId, int personaCount, List<Item> questions) {

    /**
     * @param needsRevision 정답률 80% 미만 (위험·주의)
     * @param sourceAvailable 설명서에서 근거 문장을 찾았나. false 면 제안을 만들 수 없다
     * @param warningAllowed 경고 줄을 쓸 수 있는 문항인가 (규칙 9: 가장 많이 틀린 3곳)
     * @param suggested 저장된 제안이 있나
     * @param changeType 저장된 제안의 수정 종류. 없거나 예전 제안이면 null
     * @param generationStatus 최근 만들기 작업 상태 (이슈 #114). 요청한 적 없으면 null
     */
    public record Item(
            Long questionId,
            int number,
            String title,
            String questionText,
            Level level,
            double accuracy,
            boolean needsRevision,
            boolean sourceAvailable,
            boolean warningAllowed,
            boolean suggested,
            ChangeType changeType,
            RevisionJobState generationStatus) {}
}
