package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

/** 선 그은 표를 칸 짝을 지켜 "열 제목: 값" 줄로 뽑는다. 공개 레포라 실제 보험 문서 대신 코드로 그린 PDF 를 쓴다 */
class TableAwareTextStripperTest {

    private static final PDType1Font FONT = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    private static final float H = PDRectangle.A4.getHeight();

    @Test
    void 칸_안의_작은_표는_열_제목과_값을_짝지어_쓰고_표_밖_글은_그대로_둔다() throws IOException {
        byte[] pdf = pdf(page -> {
            text(page, 60, 80, "Intro line before table.");
            // 머리 줄
            box(page, 60, 100, 160, 120);
            box(page, 160, 100, 360, 120);
            box(page, 360, 100, 540, 120);
            text(page, 70, 114, "Benefit");
            text(page, 170, 114, "Reason");
            text(page, 370, 114, "Amount");
            // 행: 급부명 | 지급사유 | 작은 표 (First | Later / 50% | 25%)
            box(page, 60, 120, 160, 180);
            box(page, 160, 120, 360, 180);
            box(page, 360, 120, 450, 140);
            box(page, 450, 120, 540, 140);
            box(page, 360, 140, 450, 160);
            box(page, 450, 140, 540, 160);
            box(page, 360, 160, 540, 180);
            text(page, 70, 154, "Surgery");
            text(page, 170, 154, "When operated");
            text(page, 370, 134, "First");
            text(page, 460, 134, "Later");
            text(page, 370, 154, "50%");
            text(page, 460, 154, "25%");
            text(page, 370, 174, "per operation");
            text(page, 60, 220, "After table.");
        });

        List<String> pages = GuidePdfText.pages(pdf);

        assertThat(pages.get(0).split("\n"))
                .containsExactly(
                        "Intro line before table.",
                        "■ Benefit: Surgery",
                        "Reason: When operated",
                        "Amount: First 50%, Later 25%",
                        "Amount: per operation",
                        "After table.");
    }

    @Test
    void 쪽을_넘어_이어진_표는_앞_쪽의_열_제목과_행_제목을_이어_쓴다() throws IOException {
        byte[] pdf = pdf(
                page -> {
                    box(page, 60, 700, 160, 720);
                    box(page, 160, 700, 360, 720);
                    box(page, 360, 700, 540, 720);
                    text(page, 70, 714, "Benefit");
                    text(page, 170, 714, "Reason");
                    text(page, 370, 714, "Amount");
                    box(page, 60, 720, 160, 760);
                    box(page, 160, 720, 360, 760);
                    box(page, 360, 720, 540, 760);
                    text(page, 70, 744, "Robot");
                    text(page, 170, 744, "When robot used");
                    text(page, 370, 744, "1 year: 100%");
                },
                page -> {
                    // 다음 쪽: 머리 줄과 행 제목 칸 없이 이어진다
                    box(page, 160, 60, 360, 100);
                    box(page, 360, 60, 540, 80);
                    box(page, 360, 80, 540, 100);
                    text(page, 170, 84, "first 1 time only");
                    text(page, 370, 74, "180 days: 50%");
                    text(page, 370, 94, "90 days: 25%");
                });

        List<String> pages = GuidePdfText.pages(pdf);

        assertThat(pages.get(0)).contains("■ Benefit: Robot", "Amount: 1 year: 100%");
        assertThat(pages.get(1).split("\n"))
                .containsExactly(
                        "■ Benefit: Robot (이어서)",
                        "Reason: first 1 time only",
                        "Amount: 180 days: 50%",
                        "Amount: 90 days: 25%");
    }

    @Test
    void 다음_쪽의_열이_다른_표에는_앞_표의_열_제목을_씌우지_않고_열마다_위에서_아래로_잇는다() throws IOException {
        // 앞 쪽: 급부명 표. 다음 쪽 위: 열 경계가 다른 지급 예시 표 (날짜 / 일 / 지급액). 예전에는 "Benefit: 2X00…" 처럼 씌웠다
        byte[] pdf = pdf(
                page -> {
                    box(page, 60, 700, 160, 720);
                    box(page, 160, 700, 360, 720);
                    box(page, 360, 700, 540, 720);
                    text(page, 70, 714, "Benefit");
                    text(page, 170, 714, "Reason");
                    text(page, 370, 714, "Amount");
                    box(page, 60, 720, 160, 760);
                    box(page, 160, 720, 360, 760);
                    box(page, 360, 720, 540, 760);
                    text(page, 70, 744, "Surgery");
                    text(page, 170, 744, "When operated");
                    text(page, 370, 744, "First 500");
                },
                page -> {
                    for (int i = 0; i < 3; i++) {
                        float l = 80 + i * 140;
                        box(page, l, 60, l + 140, 80);
                        box(page, l, 80, l + 140, 100);
                        box(page, l, 100, l + 140, 120);
                    }
                    text(page, 90, 74, "Oct 1");
                    text(page, 230, 74, "Nov 3");
                    text(page, 370, 74, "Apr 4");
                    text(page, 90, 94, "stomach");
                    text(page, 230, 94, "thyroid");
                    text(page, 370, 94, "colon");
                    text(page, 90, 114, "pay 250");
                    text(page, 230, 114, "pay 75");
                    text(page, 370, 114, "pay 150");
                });

        List<String> pages = GuidePdfText.pages(pdf);

        assertThat(pages.get(1)).doesNotContain("Benefit", "(이어서)");
        assertThat(pages.get(1).split("\n"))
                .containsExactly(
                        "■ Oct 1 · stomach · pay 250", "■ Nov 3 · thyroid · pay 75", "■ Apr 4 · colon · pay 150");
    }

    @Test
    void 칸이_하나뿐인_테두리_상자는_표로_보지_않는다() throws IOException {
        byte[] pdf = pdf(page -> {
            box(page, 60, 100, 540, 160);
            text(page, 70, 130, "Boxed notice sentence.");
        });

        assertThat(GuidePdfText.pages(pdf).get(0)).isEqualTo("Boxed notice sentence.");
    }

    interface Painter {
        void paint(PDPageContentStream page) throws IOException;
    }

    private static byte[] pdf(Painter... pages) throws IOException {
        try (PDDocument document = new PDDocument();
                var out = new ByteArrayOutputStream()) {
            for (Painter painter : pages) {
                PDPage page = new PDPage(PDRectangle.A4);
                document.addPage(page);
                try (var stream = new PDPageContentStream(document, page)) {
                    stream.setLineWidth(0.5f);
                    painter.paint(stream);
                }
            }
            document.save(out);
            return out.toByteArray();
        }
    }

    /** 위 원점 좌표로 사각형 테두리 */
    private static void box(PDPageContentStream page, float l, float t, float r, float b) throws IOException {
        page.addRect(l, H - b, r - l, b - t);
        page.stroke();
    }

    /** 위 원점 좌표 y 를 글자 바닥선으로 */
    private static void text(PDPageContentStream page, float x, float y, String s) throws IOException {
        page.beginText();
        page.setFont(FONT, 9);
        page.newLineAtOffset(x, H - y);
        page.showText(s);
        page.endText();
    }
}
