package com.sona.api.experiment.api;

import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.ExperimentType;
import java.time.LocalDateTime;
import java.util.List;

/**
 * api.md 21. 진행 화면용 (이슈 #151): personaIds 는 이 실험의 페르소나, completedPersonaIds 는 답이 저장된(풀이를 마친) 페르소나.
 * "지금 처리 중"은 저장되지 않아 보내지 않는다. completedResponses·totalResponses 는 응답 수 (페르소나 × 문항).
 */
public record ExperimentStatusResponse(
        Long experimentId,
        Long reviewId,
        ExperimentType experimentType,
        Integer roundNumber,
        ExperimentStatus status,
        LocalDateTime createdAt,
        Integer completedResponses,
        Integer totalResponses,
        List<Long> personaIds,
        List<Long> completedPersonaIds) {}
