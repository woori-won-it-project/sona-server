package com.sona.api.revision.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sona.api.global.llm.LlmClient;
import com.sona.api.global.llm.PromptTemplates;
import com.sona.api.revision.ai.RevisionAi.Draft;
import com.sona.api.revision.ai.RevisionAi.RevisionInput;
import com.sona.api.revision.domain.ChangeType;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** 수정 제안 프롬프트 버전 고르기와 급부명 넣기 (이슈 #229) */
class LlmRevisionAiTest {

    private static RevisionInput input(String benefit) {
        return new RevisionInput(
                "중환자실 치료를 1년 안에 받으면 몇 %를 받나요?",
                "25%",
                "지급금액: 특약 보험가입금액의 50% (다만, 계약일로부터 1년 미만에 지급사유 발생시 특약 보험가입금액의 25%를지급함)",
                "지급사유: 중환자실 치료를 받았을 때",
                "주)",
                false,
                57,
                81,
                "가장 많이 고른 오답: 50% (51명)",
                List.of(),
                false,
                true,
                benefit);
    }

    private static String prompt(String version, RevisionInput in) {
        LlmClient llm = mock(LlmClient.class);
        when(llm.call(eq("revision_suggest"), any(), eq(Draft.class), anyBoolean(), anyLong()))
                .thenReturn(new Draft("주) …", ChangeType.UNHIDE, "이유", List.of()));
        new LlmRevisionAi(llm, new PromptTemplates(), version).suggest(in, List.of());
        var captor = ArgumentCaptor.forClass(String.class);
        verify(llm).call(eq("revision_suggest"), captor.capture(), eq(Draft.class), anyBoolean(), anyLong());
        return captor.getValue();
    }

    @Test
    void v2_프롬프트에_급부명을_넣는다() {
        String text = prompt("v2", input("암중환자실치료비"));

        assertThat(text).contains("[급부명]\n암중환자실치료비").contains("'주)' 바로 뒤에 [급부명]을 쓰고");
        assertThat(text).doesNotContain("{{");
    }

    @Test
    void 급부명을_모르면_찾지_못함으로_알린다() {
        assertThat(prompt("v2", input(""))).contains("[급부명]\n(찾지 못함)");
    }

    /** 재실험이면 이전 회차 제안을 보여 주고 같은 표현을 반복하지 말라고 한다 (이슈 #236) */
    @Test
    void v3_프롬프트에_이전_회차_제안을_넣는다() {
        var base = input("암중환자실치료비");
        var rerun = new RevisionInput(
                base.questionText(),
                base.correctAnswer(),
                base.original(),
                base.before(),
                "",
                base.aside(),
                base.readCount(),
                base.personaCount(),
                base.misreads(),
                base.keyPhrases(),
                base.warningAllowed(),
                base.tableCell(),
                base.benefit(),
                new RevisionAi.Previous("주) 암중환자실치료비: 1년 안이면 25%를 받습니다.", true));

        String text = prompt("v3", rerun);

        assertThat(text)
                .contains("[이전 회차 제안 - 이미 문서에 반영되어 이번 실험을 했습니다]\n주) 암중환자실치료비: 1년 안이면 25%를 받습니다.")
                .contains("이전 '주)' 줄을 새 '주)' 줄로 바꿉니다")
                .contains("같은 문장·같은 표현을 되풀이하지 않습니다")
                .doesNotContain("{{");
        // 첫 실험이면 이전 제안 부분이 없다
        assertThat(prompt("v3", base)).doesNotContain("이전 회차 제안").doesNotContain("{{");
    }

    @Test
    void v1_으로_되돌릴_수_있다() {
        String text = prompt("v1", input("암중환자실치료비"));

        assertThat(text).doesNotContain("[급부명]").doesNotContain("{{");
    }
}
