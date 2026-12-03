package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.document.application.analysis.SectionBlocks.Kind;
import com.sona.api.document.application.analysis.SectionScope.Decision;
import com.sona.api.document.application.analysis.SectionScope.Reason;
import com.sona.api.document.application.analysis.SectionText.Line;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** section 방식 1단계: 글 정리 → 블록 나누기 → 빼기·항상 넣기·특약 후보 (이슈 #84) */
class SectionScopeTest {

    /** 상품요약서 모양을 줄여 만든 문서 (쪽 번호, 줄) */
    private static List<Line> summary() {
        var lines = new ArrayList<Line>();
        add(lines, 1, "상품요약서 표지");
        add(lines, 2, "1. 상품의 특이사항 및 보험가입자격요건", "가. 상품의 특이사항", "-. 해약환급금 미지급형 선택가능", "-. 가입한도");
        add(lines, 4, "2. 보험금 지급사유 및 지급제한사항", "가. 상품의 구성", "구성 표");
        add(lines, 5, "나. 보험금 지급사유 및 보험급부별 보험금 지급제한 사유", "-. 무배당우리WON하는암보험", "주계약 지급 내용");
        add(lines, 6, "-. 무배당WON암수술특약A(L1)", "암수술 1회당 지급", "가. 남성형", "나. 여성형", "7. 목록 줄은 장이 아님");
        add(lines, 7, "-. 무배당WON암수술특약A(L2)", "암수술 1회당 지급");
        add(lines, 8, "-. 무배당큰특약A(L1)", "가".repeat(SectionScope.MAX_BLOCK_CHARS + 1));
        add(lines, 9, "-. 무배당암다빈치로봇수술특약(갱신형)", "연간 1회 한도");
        add(lines, 10, "다. 보험금 지급제한 사유", "공통 지급제한");
        add(lines, 11, "3. 보험료 산출기초", "가. 적용이율");
        add(lines, 12, "4. 계약자배당에 관한 사항", "배당 없음");
        add(lines, 13, "5. 해약환급금에 관한 사항", "예시표");
        add(lines, 14, "6. 보험가격지수", "지수");
        return lines;
    }

    private static void add(List<Line> lines, int page, String... texts) {
        for (String text : texts) {
            lines.add(new Line(page, text));
        }
    }

    @Test
    void 장_하위제목_상품_머리줄에서_나누고_본문_번호_목록은_무시한다() {
        var blocks = SectionBlocks.split(summary());

        assertThat(blocks)
                .extracting(Block::kind, Block::title)
                .containsExactly(
                        tuple(Kind.PREFACE, ""),
                        tuple(Kind.CHAPTER, "1. 상품의 특이사항 및 보험가입자격요건"),
                        tuple(Kind.CHAPTER, "2. 보험금 지급사유 및 지급제한사항"),
                        tuple(Kind.SUBSECTION, "가. 상품의 구성"),
                        tuple(Kind.SUBSECTION, "나. 보험금 지급사유 및 보험급부별 보험금 지급제한 사유"),
                        tuple(Kind.MAIN, "-. 무배당우리WON하는암보험"),
                        tuple(Kind.RIDER, "-. 무배당WON암수술특약A(L1)"),
                        tuple(Kind.RIDER, "-. 무배당WON암수술특약A(L2)"),
                        tuple(Kind.RIDER, "-. 무배당큰특약A(L1)"),
                        tuple(Kind.RIDER, "-. 무배당암다빈치로봇수술특약(갱신형)"),
                        tuple(Kind.SUBSECTION, "다. 보험금 지급제한 사유"),
                        tuple(Kind.CHAPTER, "3. 보험료 산출기초"),
                        tuple(Kind.CHAPTER, "4. 계약자배당에 관한 사항"),
                        tuple(Kind.CHAPTER, "5. 해약환급금에 관한 사항"),
                        tuple(Kind.CHAPTER, "6. 보험가격지수"));
        var surgery = blocks.get(6);
        assertThat(surgery.text()).contains("가. 남성형", "나. 여성형", "7. 목록 줄은 장이 아님");
        assertThat(surgery.startPage()).isEqualTo(6);
        // 장 1 안의 "-." 줄은 특약이 아니다 (지급사유 장 안에서만 나눈다)
        assertThat(blocks.get(1).text()).contains("-. 가입한도");
    }

    @Test
    void 기호가_다른_특약_머리줄과_본문_번호_목록을_구분한다() {
        // 보장보험·종신보험 모양 (이슈 #124): 특약 머리줄이 "■ 무배당…", 1장 안에 "2. 보험기간 …", 지급사유 장 안에 "3. 항암약물치료비"·"다. 다만, …"
        var lines = new ArrayList<Line>();
        add(lines, 2, "1. 상품의 특이사항 및 보험가입자격요건", "2. 보험기간, 보험료 납입기간, 가입나이", "3. 가입한도");
        add(lines, 4, "2. 보험금 지급사유 및 지급제한사항", "가. 상품의 구성", "나. 보험금 지급사유");
        add(lines, 5, "■ 무배당우리WON하는보장보험", "주계약 지급 내용", "3. 항암약물치료비", "다. 다만, 해당 연도의 계약해당일이 없는 경우");
        add(lines, 6, "■ 무배당1-5종수술특약A(회당)(L1)", "수술 1회당 지급");
        add(lines, 7, "- 무배당암진단특약A", "암 진단 시 지급");
        add(lines, 8, "다. 보험금 지급제한 사유", "공통 지급제한");
        add(lines, 9, "3. 보험료 산출기초", "적용이율");

        assertThat(SectionBlocks.split(lines))
                .extracting(Block::kind, Block::title)
                .containsExactly(
                        tuple(Kind.CHAPTER, "1. 상품의 특이사항 및 보험가입자격요건"),
                        tuple(Kind.CHAPTER, "2. 보험금 지급사유 및 지급제한사항"),
                        tuple(Kind.SUBSECTION, "가. 상품의 구성"),
                        tuple(Kind.SUBSECTION, "나. 보험금 지급사유"),
                        tuple(Kind.MAIN, "■ 무배당우리WON하는보장보험"),
                        tuple(Kind.RIDER, "■ 무배당1-5종수술특약A(회당)(L1)"),
                        tuple(Kind.RIDER, "- 무배당암진단특약A"),
                        tuple(Kind.SUBSECTION, "다. 보험금 지급제한 사유"),
                        tuple(Kind.CHAPTER, "3. 보험료 산출기초"));
    }

    @Test
    void 장_구조가_없는_문서는_쪽_순서대로_한도까지_고른다() {
        var lines = new ArrayList<Line>();
        add(lines, 1, "상품설명서", "가".repeat(30));
        add(lines, 2, "나".repeat(40));
        add(lines, 3, "다".repeat(40));

        var scope = SectionScope.judge(SectionBlocks.split(lines));
        assertThat(scope.chars(Decision.ALWAYS)).isZero();

        var pages = SectionSelection.byPage(lines, 80);
        assertThat(pages).extracting(Block::title).containsExactly("1쪽", "2쪽");
        assertThat(pages.getFirst().text()).startsWith("상품설명서");
    }

    @Test
    void 빼기와_항상_넣기와_특약_후보를_정한다() {
        var scope = SectionScope.judge(SectionBlocks.split(summary()));

        assertThat(scope.blocks())
                .extracting(j -> j.block().title(), SectionScope.Judged::decision, SectionScope.Judged::reason)
                .containsExactly(
                        tuple("", Decision.EXCLUDED, Reason.OUT_OF_SCOPE),
                        tuple("1. 상품의 특이사항 및 보험가입자격요건", Decision.ALWAYS, Reason.ESSENTIAL),
                        tuple("2. 보험금 지급사유 및 지급제한사항", Decision.ALWAYS, Reason.ESSENTIAL),
                        tuple("가. 상품의 구성", Decision.ALWAYS, Reason.ESSENTIAL),
                        tuple("나. 보험금 지급사유 및 보험급부별 보험금 지급제한 사유", Decision.ALWAYS, Reason.ESSENTIAL),
                        tuple("-. 무배당우리WON하는암보험", Decision.ALWAYS, Reason.ESSENTIAL),
                        tuple("-. 무배당WON암수술특약A(L1)", Decision.CANDIDATE, Reason.RIDER_CANDIDATE),
                        tuple("-. 무배당WON암수술특약A(L2)", Decision.EXCLUDED, Reason.L2_DUPLICATE),
                        tuple("-. 무배당큰특약A(L1)", Decision.EXCLUDED, Reason.TOO_LONG),
                        tuple("-. 무배당암다빈치로봇수술특약(갱신형)", Decision.CANDIDATE, Reason.RIDER_CANDIDATE),
                        tuple("다. 보험금 지급제한 사유", Decision.ALWAYS, Reason.ESSENTIAL),
                        tuple("3. 보험료 산출기초", Decision.EXCLUDED, Reason.OUT_OF_SCOPE),
                        tuple("4. 계약자배당에 관한 사항", Decision.EXCLUDED, Reason.DIVIDEND),
                        tuple("5. 해약환급금에 관한 사항", Decision.EXCLUDED, Reason.SURRENDER_VALUE),
                        tuple("6. 보험가격지수", Decision.EXCLUDED, Reason.OUT_OF_SCOPE));
        assertThat(scope.count(Reason.L2_DUPLICATE)).isEqualTo(1);
        assertThat(scope.with(Decision.CANDIDATE)).hasSize(2);
    }

    @Test
    void 글자_수는_공백_제외와_공백_포함을_따로_센다() {
        var block = new Block(Kind.RIDER, 2, "2. 보험금 지급사유", "-. 무배당A특약", 1, 1, "가 나\n다");
        assertThat(block.chars()).isEqualTo(3);
        assertThat(block.length()).isEqualTo(5);
    }

    @Test
    void 줄_앞뒤_공백과_표_칸_사이_긴_공백을_정리하고_쪽_번호를_남긴다() {
        assertThat(SectionText.clean("  보험금\t\t지급   1회　한도   ")).isEqualTo("보험금 지급 1회 한도");
        assertThat(SectionText.lines(List.of("첫 줄\n\n   \n둘째  줄", "셋째 줄")))
                .containsExactly(new Line(1, "첫 줄"), new Line(1, "둘째 줄"), new Line(2, "셋째 줄"));
    }

    @Test
    void PDF_순서대로_쪽별로_읽는다() throws Exception {
        byte[] pdf = PdfFixture.pdf("Cover", "Article 1    (Payment)\nPay   after proof.");

        var lines = SectionText.read(new Pdf("summary.pdf", pdf), () -> {});

        assertThat(lines)
                .containsExactly(
                        new Line(1, "Cover"), new Line(2, "Article 1 (Payment)"), new Line(2, "Pay after proof."));
    }

    private static org.assertj.core.groups.Tuple tuple(Object... values) {
        return org.assertj.core.groups.Tuple.tuple(values);
    }
}
