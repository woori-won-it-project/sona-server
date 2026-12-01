package com.sona.api.revision.ai;

import com.sona.api.global.llm.LlmClient;
import com.sona.api.global.llm.PromptTemplates;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** OpenAI GPT 로 수정 제안을 만든다. 프롬프트는 resources/prompts/revision_suggest_v1.md */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sona.llm.provider", havingValue = "openai")
public class LlmRevisionAi implements RevisionAi {

    private final LlmClient llm;
    private final PromptTemplates prompts;

    @Override
    public Draft suggest(RevisionInput in, List<String> problems) {
        String prompt = prompts.render(
                "revision_suggest",
                Map.ofEntries(
                        Map.entry("question", in.questionText()),
                        Map.entry("answer", in.correctAnswer() == null ? "" : in.correctAnswer()),
                        Map.entry("readers", readers(in)),
                        Map.entry("misreads", in.misreads()),
                        Map.entry("anchors", list(in.keyPhrases())),
                        Map.entry(
                                "warning",
                                in.warningAllowed()
                                        ? "이 문항은 경고 줄을 한 줄 써도 됩니다."
                                        : "이 문항에는 경고 줄('⚠️')을 쓰지 마세요. 문서 전체에서 경고 줄은 가장 많이 틀린 3곳에만 씁니다."),
                        Map.entry("before", in.before()),
                        Map.entry("original", in.original()),
                        Map.entry("after", in.after()),
                        Map.entry(
                                "problems",
                                problems.isEmpty() ? "" : "\n[이전 수정안의 문제 - 고쳐서 다시 쓰세요]\n" + list(problems))));
        return llm.call("revision_suggest", prompt, Draft.class, true, 6000);
    }

    private static String readers(RevisionInput in) {
        String where = in.aside() ? "괄호·주석 안에 있는 문장입니다. " : "";
        return in.readCount() == null
                ? where + "읽은 사람 수 기록은 없습니다."
                : where + in.personaCount() + "명 중 " + in.readCount() + "명만 이 문장을 읽었습니다.";
    }

    private static String list(List<String> items) {
        return items.isEmpty() ? "(없음)" : "- " + String.join("\n- ", items);
    }
}
