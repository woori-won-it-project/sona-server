package com.sona.api.revision.ai;

import com.sona.api.global.llm.LlmClient;
import com.sona.api.global.llm.PromptTemplates;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * OpenAI GPT 로 수정 제안을 만든다. 프롬프트는 resources/prompts/revision_suggest_{버전}.md, 버전은 sona.revision.prompt-version (기본
 * v2: 표 주)에 급부명·금액 기준을 넣게 한 판, 이슈 #229)
 */
@Component
@ConditionalOnProperty(name = "sona.llm.provider", havingValue = "openai")
public class LlmRevisionAi implements RevisionAi {

    /** 근거가 표 칸일 때: 표를 문장으로 바꾸면 담당자가 표에 넣을 수 없고, 주어를 지어내다 사실이 틀린다 (이슈 #173) */
    /**
     * 근거가 표 칸일 때 (이슈 #173, #209). [고칠 문장]은 표를 읽으면서 "열 제목: 조건 → 금액" 모양으로 바꾼 글이라, 이를 고쳐 쓰면 담당자가 표에
     * 옮길 수 없고 기준 날짜 같은 말이 빠졌다. 표는 그대로 두고 표 아래 '주)' 줄만 받는다. 서버가 원래 표 글 뒤에 붙인다
     */
    static final String TABLE_CELL = """
            이 근거는 표 안의 칸입니다. [고칠 문장]은 표를 읽으면서 "열 제목: 조건 → 금액" 처럼 바꾼 글이고, 실제 문서는 표입니다.
            - 표의 칸은 고치지 않습니다. 표를 문장으로 바꾸거나, "→" 나 "지급금액:" 같은 읽기용 표시를 다시 쓰지 마세요.
            - revised 에는 표 바로 아래에 붙일 '주)' 줄만 씁니다. 한두 줄, 줄마다 '주)' 로 시작합니다. (맨 아래 안내보다 이 지시가 먼저입니다)
            - 주)에는 표 내용을 그대로 되풀이하지 마세요. [가상 소비자 테스트에서 드러난 오해]를 보고, 소비자가 헷갈린 점을 풀어 줍니다.
              예: 표가 "180일 경과 이내 → 25%" 이고 180일째를 헷갈렸다면 → 주) 최초계약의 계약일부터 180일째 되는 날까지는 특약보험가입금액의 25%를 지급합니다.
            - 기간·금액의 기준(예: 최초계약의 계약일로부터)을 빼지 말고 주)에도 함께 씁니다.
            - 이 경우 '⚠️ 꼭 확인하세요:' 줄은 쓰지 않습니다.""";

    static final String SENTENCE = "본문 문장입니다. 위 규칙대로 문장을 고쳐 씁니다.";

    private final LlmClient llm;
    private final PromptTemplates prompts;
    private final String promptVersion;

    public LlmRevisionAi(
            LlmClient llm, PromptTemplates prompts, @Value("${sona.revision.prompt-version:v2}") String promptVersion) {
        this.llm = llm;
        this.prompts = prompts;
        this.promptVersion = promptVersion;
    }

    @Override
    public Draft suggest(RevisionInput in, List<String> problems) {
        String prompt = prompts.render(
                "revision_suggest",
                promptVersion,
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
                        Map.entry(
                                "benefit", in.benefit() == null || in.benefit().isBlank() ? "(찾지 못함)" : in.benefit()),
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
