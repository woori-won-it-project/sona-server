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
 * v3: 재실험이면 이전 회차 제안을 보여 주고 한 번 더 다듬게 한 판, 이슈 #236. v2 는 표 주)에 급부명·금액 기준을 넣게 한 판, 이슈 #229)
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

    /** 이전 회차 제안이 이번 문서에 반영되어 있을 때: 그 글을 한 번 더 다듬는다 (이슈 #236) */
    static final String PREVIOUS_APPLIED = """
            [이전 회차 제안 - 이미 문서에 반영되어 이번 실험을 했습니다]
            %s

            [다시 다듬기]
            이번에는 이전 제안이 반영된 글을 한 번 더 다듬습니다. %s
            - 이전 제안의 사실(숫자·기간·비율·금액·조건·기준·급부명·예외)은 하나도 빼거나 흐리지 않습니다. 이 사실들 덕분에 소비자가 덜 틀렸습니다.
            - 이전 제안과 같은 문장·같은 표현을 되풀이하지 않습니다. 문장 순서, 문장을 시작하는 말, 예로 드는 소비자 상황, 정답과 오답을 비교하는 방식을 바꿔 새로 씁니다.
            - [가상 소비자 테스트에서 드러난 오해]는 이전 제안을 반영한 뒤의 결과입니다. 아직 남은 오해(가장 많이 고른 오답)를 먼저 풀어 줍니다.
            - changes 에는 이전 제안에서 무엇을 더 다듬었는지 씁니다.""";

    /** 이전 회차 제안을 이번 문서에서 찾지 못했을 때: 참고만 하고 같은 표현은 피한다 (이슈 #236) */
    static final String PREVIOUS_REFERENCE = """
            [이전 회차 제안 - 참고용]
            %s

            [다시 다듬기]
            지난 회차에 위 제안을 냈습니다. 같은 문장·같은 표현을 되풀이하지 말고, 이번 실험에서 남은 오해를 보고 새로 씁니다. 이전 제안에 있던 사실(숫자·기간·비율·금액·조건·기준·급부명)은 빼지 않습니다.""";

    static final String TABLE_REPLACE =
            "표 칸이므로 [고칠 문장] 아래에 붙어 있던 이전 '주)' 줄을 새 '주)' 줄로 바꿉니다. 이전 '주)'는 지워지고 새 '주)'가 그 자리에 들어갑니다.";

    static final String SENTENCE_REPLACE = "[고칠 문장]이 곧 이전 제안이 반영된 글입니다.";

    private final LlmClient llm;
    private final PromptTemplates prompts;
    private final String promptVersion;

    public LlmRevisionAi(
            LlmClient llm, PromptTemplates prompts, @Value("${sona.revision.prompt-version:v3}") String promptVersion) {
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
                        Map.entry("previous", previous(in)),
                        Map.entry(
                                "problems",
                                problems.isEmpty() ? "" : "\n[이전 수정안의 문제 - 고쳐서 다시 쓰세요]\n" + list(problems))));
        return llm.call("revision_suggest", prompt, Draft.class, true, 6000);
    }

    static String previous(RevisionInput in) {
        var p = in.previous();
        if (p == null || p.text() == null || p.text().isBlank()) {
            return "";
        }
        String text = p.text().strip();
        return "\n"
                + (p.applied()
                        ? PREVIOUS_APPLIED.formatted(text, in.tableCell() ? TABLE_REPLACE : SENTENCE_REPLACE)
                        : PREVIOUS_REFERENCE.formatted(text))
                + "\n";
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
