package com.sona.api.experiment.application;

import com.sona.api.persona.domain.InfoPath;
import com.sona.api.persona.engine.PersonaProfile;
import java.util.List;

/**
 * 백그라운드 실행에 필요한 값만 미리 꺼내 둔 것 (스레드 사이에 JPA 엔티티를 넘기지 않으려고).
 *
 * @param memoDocChars 메모 한도를 정할 설명서 길이. 첫 실험이면 이번 설명서 길이, 재실험이면 첫 실험 설명서 길이
 *     (고친 설명서가 길어져도 같은 사람의 기억 용량은 그대로 두려고, 이슈 #30)
 * @param baselineText 재실험이면 첫 실험 설명서 글, 첫 실험이면 null. 고친 문장이 원래 문장의 읽기 제비를 물려받게 한다
 * @param rootExperimentId 재실험이면 첫 실험 id, 첫 실험이면 null. 바뀌지 않은 부분(용어 목록·구간 메모·답)을 여기서 가져다 쓴다
 */
public record RunPlan(
        long experimentId,
        boolean initial,
        long guideDocumentId,
        String guideText,
        int memoDocChars,
        String baselineText,
        Long rootExperimentId,
        List<PersonaSlot> personas,
        List<QuestionSnapshot> questions) {

    /** card: 답할 때 소개 글 (답하는 습관 포함), readingCard: 읽고 메모할 때 소개 글 (메모 습관 포함) */
    public record PersonaSlot(
            long reviewPersonaId, PersonaProfile profile, InfoPath infoPath, String card, String readingCard) {}

    public record QuestionSnapshot(
            long questionId, String questionText, String referenceAnswer, String referenceReason) {}

    public boolean needsAgentTalk() {
        return personas.stream().anyMatch(p -> p.infoPath() == InfoPath.AGENT_TALK);
    }
}
