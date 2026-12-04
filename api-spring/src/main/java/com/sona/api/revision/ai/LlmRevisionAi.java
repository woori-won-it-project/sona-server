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

    /** 근거가 표 칸일 때: 표를 문장으로 바꾸면 담당자가 표에 넣을 수 없고, 주어를 지어내다 사실이 틀린다 (이슈 #173) */
    static final String TABLE_CELL = """
            이 근거는 표 안의 칸입니다. 표를 문장으로 바꾸지 마세요.
            - 첫 줄에는 그 칸에 그대로 넣을 짧은 표현만 씁니다. 주어나 서술어("…은 …입니다")를 붙이지 말고, 칸 안의 말만 쉽게 다듬습니다.
            - 소비자가 놓친 한도·조건을 따로 알려야 하면, 다음 줄에 표 아래에 붙일 '주)' 한 줄을 씁니다. 예: 주) 다빈치로봇수술비는 가입 후 180일 이내에 받으면 25%만 지급합니다.
            - 표의 줄·열 제목(급부명 등)과 칸의 짝을 바꾸지 마세요. 앞뒤 문장에 있는 열 제목을 보고 어느 칸인지 확인합니다.
            - 이 경우 '⚠️ 꼭 확인하세요:' 줄 대신 '주)' 줄을 씁니다.""";

    static final String SENTENCE = "본문 문장입니다. 위 규칙대로 문장을 고쳐 씁니다.";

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
                                        : "이 문항에는 경고 줄('⚠️')을 쓰지 마세요. 문서 전체에서 경고 줄은 가장 많이 틀린 1곳에만 씁니다."),
                        Map.entry("table", in.tableCell() ? TABLE_CELL : SENTENCE),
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
