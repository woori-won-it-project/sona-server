package com.sona.api.persona.ai;

import com.sona.api.global.llm.LlmMetrics;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * AI 를 부르지 않는 가짜 구현 (기본값, mock 프로필·테스트용). 같은 입력이면 언제나 같은 결과를 낸다.
 * 결과는 화면·흐름 확인용일 뿐 실험 의미는 없다.
 *
 * <p>{@code sona.llm.mock-delay}(기본 0)를 주면 페르소나 읽기·답하기 호출마다 그만큼 기다린다. 배포·종료 중 실험이 이어지는지 로컬에서 몇 분짜리
 * 실험으로 확인할 때 쓴다 (이슈 #188).
 */
@Component
@ConditionalOnProperty(name = "sona.llm.provider", havingValue = "mock", matchIfMissing = true)
public class MockPersonaAi implements PersonaAi {

    private final LlmMetrics metrics;
    private final Duration delay;

    public MockPersonaAi(LlmMetrics metrics, @Value("${sona.llm.mock-delay:0s}") Duration delay) {
        this.metrics = metrics;
        this.delay = delay;
    }

    private void pause() {
        if (delay.isZero()) {
            return;
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("모의 호출 대기 중 중단됨", e);
        }
    }

    private static final List<String> SAMPLE_TERMS = List.of("암 주요치료", "호르몬 관련 치료제", "보험요율", "해약환급금", "갱신형");

    @Override
    public List<GeneratedOptions> generateOptions(String guideText, List<QuestionBrief> questions) {
        metrics.recordMock("question_options");
        List<GeneratedOptions> out = new ArrayList<>();
        for (QuestionBrief q : questions) {
            List<String> phrases = Arrays.stream(q.questionText().split("\\s+"))
                    .map(w -> w.replaceAll("[^가-힣0-9,%]", ""))
                    .filter(w -> w.length() >= 3 && guideText.contains(w))
                    .limit(2)
                    .toList();
            out.add(new GeneratedOptions(
                    q.questionId(),
                    "[정답] " + q.referenceAnswer(),
                    List.of(new WrongOption("[오해] 더 받는다고 믿음", true), new WrongOption("[오해] 덜 받는다고 믿음", false)),
                    phrases));
        }
        return out;
    }

    @Override
    public List<String> extractHardTerms(String guideText) {
        metrics.recordMock("guide_hard_terms");
        return SAMPLE_TERMS.stream().filter(guideText::contains).toList();
    }

    @Override
    public String agentTalk(String guideText) {
        metrics.recordMock("persona_agent_talk");
        String first = guideText.lines().findFirst().orElse("");
        return first + " 자세한 조건은 약관에 있어요.";
    }

    @Override
    public Memo writeMemo(String personaCard, String pathName, String seenText, int memoBudget) {
        metrics.recordMock("persona_read");
        pause();
        List<String> lines = seenText.lines().filter(l -> !l.isBlank()).limit(5).toList();
        return new Memo("(모의 응답) " + pathName, lines);
    }

    @Override
    public List<PersonaAnswer> answer(String personaCard, String memo, List<QuestionWithOptions> questions) {
        metrics.recordMock("persona_answer");
        pause();
        return questions.stream()
                .map(q -> {
                    int pick = (int)
                            ((q.questionId() + memo.length()) % q.options().size());
                    // 모의: 첫 메모 줄을 보고 골랐다고 둔다 (리포트 메모 칠하기 확인용)
                    return new PersonaAnswer(
                            q.questionId(),
                            q.options().get(pick).key(),
                            "(모의 응답) 메모를 보고 골랐습니다.",
                            memo.isBlank() ? List.of() : List.of(1));
                })
                .toList();
    }
}
