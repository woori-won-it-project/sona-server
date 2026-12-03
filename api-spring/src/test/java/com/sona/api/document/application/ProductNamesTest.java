package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sona.api.document.application.ProductNames.TitleLine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 이슈 #126: 앞 2쪽에서 상품명 뽑기와 비교. 표지 줄은 실제 문서를 PDFBox 로 읽은 값(글자 크기 pt, 글) */
class ProductNamesTest {

    /** data/raw/bench/terms.pdf 1쪽 */
    static final List<TitleLine> BENCH_TERMS =
            List.of(new TitleLine(36, "무배당엔젤"), new TitleLine(36, "New독특한암치료보험(갱신형)"));

    /** data/raw/bench/summary.pdf 1~2쪽 (1쪽은 제작일자, 표지 제목은 18pt) */
    static final List<TitleLine> BENCH_SUMMARY = List.of(
            new TitleLine(11, "[제작일자 : 2026.07.01]"),
            new TitleLine(18, "상품요약서"),
            new TitleLine(18, "무배당우리WON하는암보험"),
            new TitleLine(12, "1. 상품의 특이사항 및 보험가입자격요건"),
            new TitleLine(11, "무배당우리 WON 하는암보험은 주계약에서 사망을 보장하는 형태로서"));

    /** 삼성화재 실손의료비보험 약관 1쪽 */
    static final List<TitleLine> SAMSUNG_TERMS = List.of(
            new TitleLine(16, "삼성화재"),
            new TitleLine(55, "실손의료비보험"),
            new TitleLine(20, "무배당 삼성화재 다이렉트"),
            new TitleLine(16, "2"),
            new TitleLine(16, ".1"),
            new TitleLine(9, "보험약관"),
            new TitleLine(20, "[계약전환용]"));

    @Test
    void 표지에서_가장_큰_글자의_상품명을_뽑는다() {
        assertThat(ProductNames.fromTitles(BENCH_TERMS)).hasValue("무배당엔젤 New독특한암치료보험(갱신형)");
        assertThat(ProductNames.fromTitles(BENCH_SUMMARY)).hasValue("무배당우리WON하는암보험");
        assertThat(ProductNames.fromTitles(SAMSUNG_TERMS)).hasValue("실손의료비보험");
    }

    @Test
    void 큰_글자가_상품명이_아니면_다음_크기를_본다() {
        var lines = List.of(new TitleLine(40, "보험약관"), new TitleLine(30, "무배당 든든한 종신보험"), new TitleLine(10, "본문"));

        assertThat(ProductNames.fromTitles(lines)).hasValue("무배당 든든한 종신보험");
        // 보험금 지급사유 같은 제목은 "…보험" 으로 끝나지 않아 상품명이 아니다
        assertThat(ProductNames.fromTitles(List.of(new TitleLine(20, "보험금 지급사유"))))
                .isEmpty();
    }

    @Test
    void 표지에_없으면_무배당_패턴으로_찾는다() {
        String text = "이 상품요약서는 보험약관 등 무배당우리WON하는암보험의 기초서류에 기재된\n주요내용을 요약한 것";

        assertThat(ProductNames.extract(List.of(new TitleLine(11, "[제작일자 : 2026.07.01]")), text))
                .hasValue("무배당우리WON하는암보험");
        assertThat(ProductNames.fromText("(무)행복한 치아보험(갱신형) 보험료 안내")).hasValue("(무)행복한 치아보험(갱신형)");
        // 보험료·보험금 앞에서 끊지 않는다
        assertThat(ProductNames.fromText("무배당 보험료 납입면제 건강보험 약관")).hasValue("무배당 보험료 납입면제 건강보험");
        assertThat(ProductNames.fromText("보험금 지급 안내")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "무배당엔젤 New독특한암치료보험(갱신형) | (무)엔젤New 독특한 암치료보험 상품설명서",
                "무배당우리WON하는암보험 | 무배당 우리 WON 하는 암보험 2026 보통약관",
                "실손의료비보험 | 무배당 삼성화재 다이렉트 실손의료비보험(2605.1)",
                "우리WON하는암보험 V2 상품요약서 | 무배당우리WON하는암보험[2026.07]",
                "실손의료비보험 보험약관 | 실손의료비보험"
            })
    void 표기_차이는_같은_상품으로_본다(String terms, String guide) {
        assertThat(ProductNames.sameProduct(terms, guide)).isTrue();
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {"무배당엔젤 New독특한암치료보험(갱신형) | 무배당우리WON하는암보험", "무배당 든든한 종신보험 | 무배당 든든한 치아보험", "실손의료비보험 | 무배당 우리 운전자보험"})
    void 다른_상품은_다르다고_본다(String terms, String guide) {
        assertThat(ProductNames.sameProduct(terms, guide)).isFalse();
    }

    @Test
    void 비교용_이름은_괄호_무배당_문서종류_숫자_공백을_뺀다() {
        assertThat(ProductNames.key("(무) 엔젤 New 독특한암치료보험(갱신형) 2026 상품설명서")).isEqualTo("엔젤new독특한암치료보험");
        assertThat(ProductNames.key("무배당우리WON하는암보험 특별약관")).isEqualTo("우리won하는암보험");
        assertThat(ProductNames.sameProduct("상품설명서", "무배당우리WON하는암보험")).isFalse();
    }

    /**
     * 로컬 실제 문서 확인용. 금감원·보험사 원문은 커밋하지 않으므로 {@code SONA_PRODUCT_PDF_DIR} 에 terms.pdf·summary.pdf 가
     * 있을 때만 돈다 (예: data/raw/bench).
     */
    @Test
    void 로컬_실제_문서에서_상품명을_뽑는다() throws Exception {
        String dir = System.getenv("SONA_PRODUCT_PDF_DIR");
        assumeTrue(dir != null && Files.isRegularFile(Path.of(dir, "terms.pdf")));
        Path terms = Path.of(dir, "terms.pdf");
        Path summary = Path.of(dir, "summary.pdf");

        assertThat(ProductNames.read(() -> Files.newInputStream(terms))).hasValue("무배당엔젤 New독특한암치료보험(갱신형)");
        assertThat(ProductNames.read(() -> Files.newInputStream(summary))).hasValue("무배당우리WON하는암보험");
    }
}
