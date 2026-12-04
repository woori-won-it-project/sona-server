package com.sona.api.persona.ai;

import com.sona.api.global.llm.LlmClient;
import com.sona.api.global.llm.LlmRetry;
import com.sona.api.global.llm.PromptTemplates;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** OpenAI GPT 로 페르소나 실험의 AI 작업을 한다. 프롬프트는 resources/prompts/*_v1.md */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sona.llm.provider", havingValue = "openai")
public class LlmPersonaAi implements PersonaAi {

    private final LlmClient llm;
    private final PromptTemplates prompts;
    // 페르소나 읽기·답하기는 81명 x 2번 불러 하나만 실패해도 실험이 실패한다. 429·5xx·시간 초과만 다시 부른다 (이슈 #136)
    private final LlmRetry retry;

    // structured output 모양 (GPT 응답을 이 record 로 받는다)
    public record OptionsOutput(List<GeneratedOptions> items) {}

    public record TermsOutput(List<String> terms) {}

    public record TalkOutput(String talk) {}

    public enum Choice {
        A,
        B,
        C
    }

    /** @param memoLines 이 답을 고를 때 본 메모 줄 번호 (1부터). 메모에서 떠올린 줄이 없으면 빈 목록 */
    public record AnswerItem(long questionId, Choice choice, String reason, List<Integer> memoLines) {}

    public record AnswersOutput(List<AnswerItem> answers) {}

    @Override
    public List<GeneratedOptions> generateOptions(String guideText, List<QuestionBrief> questions) {
        String block = questions.stream()
                .map(q -> q.questionId() + ". " + q.questionText() + "\n   기준 답: " + q.referenceAnswer() + " - "
                        + q.referenceReason())
                .collect(Collectors.joining("\n"));
        String prompt = prompts.render("question_options", Map.of("questions", block, "guide", guideText));
        return llm.call("question_options", prompt, OptionsOutput.class, true, 16000)
                .items();
    }

    @Override
    public List<String> extractHardTerms(String guideText) {
        String prompt = prompts.render("guide_hard_terms", Map.of("guide", guideText));
        return llm.call("guide_hard_terms", prompt, TermsOutput.class, false, 2000)
                .terms();
    }

    @Override
    public String agentTalk(String guideText) {
        String prompt = prompts.render("persona_agent_talk", Map.of("guide", guideText));
        return llm.call("persona_agent_talk", prompt, TalkOutput.class, false, 2000)
                .talk();
    }

    @Override
    public Memo writeMemo(String personaCard, String pathName, String seenText, int memoBudget) {
        String prompt = prompts.render(
                "persona_read",
                Map.of(
                        "card", personaCard,
                        "pathName", pathName,
                        "budget", String.valueOf(memoBudget),
                        "seen", seenText));
        return retry.call("persona_read", () -> llm.callOnce("persona_read", prompt, Memo.class, false, 4000));
    }

    @Override
    public List<PersonaAnswer> answer(String personaCard, String memo, List<QuestionWithOptions> questions) {
        String block = questions.stream()
                .map(q -> q.questionId() + ". " + q.questionText() + "\n"
                        + q.options().stream()
                                .map(o -> "   " + o.key() + ". " + o.text())
                                .collect(Collectors.joining("\n")))
                .collect(Collectors.joining("\n"));
        List<String> lines = memoLines(memo);
        String prompt = prompts.render(
                "persona_answer", Map.of("card", personaCard, "memo", numbered(lines), "questions", block));
        return retry
                .call("persona_answer", () -> llm.callOnce("persona_answer", prompt, AnswersOutput.class, false, 4000))
                .answers()
                .stream()
                .map(a -> new PersonaAnswer(
                        a.questionId(),
                        a.choice() == null ? null : a.choice().name(),
                        a.reason(),
                        validLines(a.memoLines(), lines.size())))
                .toList();
    }

    /** 메모 줄 (빈 줄 빼고 앞의 "- " 를 뗀다). 리포트 화면도 같은 방식으로 줄을 나눠 번호가 맞는다 */
    static List<String> memoLines(String memo) {
        if (memo == null) {
            return List.of();
        }
        return memo.lines()
                .map(l -> l.replaceFirst("^ *- ?", "").strip())
                .filter(l -> !l.isEmpty())
                .toList();
    }

    /** "1. …" 처럼 줄 번호를 붙인 메모 */
    static String numbered(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            sb.append(i + 1).append(". ").append(lines.get(i)).append("\n");
        }
        return sb.toString().stripTrailing();
    }

    /** 있는 줄 번호만, 겹치지 않게, 최대 3개 */
    static List<Integer> validLines(List<Integer> picked, int count) {
        if (picked == null) {
            return List.of();
        }
        return picked.stream()
                .filter(n -> n != null && n >= 1 && n <= count)
                .distinct()
                .limit(3)
                .toList();
    }
}
