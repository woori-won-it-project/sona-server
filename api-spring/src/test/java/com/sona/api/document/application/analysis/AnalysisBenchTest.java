package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 측정 도구가 키·DB 없이(mock) 끝까지 돌아 결과 파일을 만드는지 (이슈 #81) */
class AnalysisBenchTest {

    @TempDir
    Path dir;

    @Test
    void mock_으로_끝까지_돌아_runs_csv_와_질문_json_과_요약을_만든다() throws Exception {
        var docs = AnalysisBench.MockFixtures.write(dir);
        var options = AnalysisBench.Options.parse(new String[] {
            "--mock",
            "--terms=" + docs[0],
            "--guide=" + docs[1],
            "--runs=2",
            "--name=mock-check",
            "--out=" + dir.resolve("out"),
            "--env=" + dir.resolve("no-such.env")
        });
        var console = new ByteArrayOutputStream();

        Path result = AnalysisBench.run(options, input("y\n"), new PrintStream(console, true, StandardCharsets.UTF_8));

        assertThat(result).isEqualTo(dir.resolve("out").resolve("mock-check"));
        List<String> lines = Files.readAllLines(result.resolve("runs.csv"));
        assertThat(lines).hasSize(3); // 머리글 + 2회
        List<String> header = Arrays.asList(lines.getFirst().split(","));
        assertThat(header)
                .contains(
                        "total_ms",
                        "product_analysis_ms",
                        "question_generation_ms",
                        "gpt_calls",
                        "input_tokens",
                        "output_tokens",
                        "reasoning_tokens",
                        "verified_questions",
                        "evidence_rejected");
        for (String line : lines.subList(1, 3)) {
            var row = line.split(",", -1);
            assertThat(row[header.indexOf("success")]).isEqualTo("true");
            assertThat(row[header.indexOf("total_ms")]).isNotBlank();
            assertThat(row[header.indexOf("product_analysis_ms")]).isNotBlank();
            assertThat(row[header.indexOf("gpt_calls")])
                    .isEqualTo("3"); // 상품분석 1 + 질문생성 1 + 이유 다시쓰기 1 (#95 이후 compact 모드)
            assertThat(row[header.indexOf("input_tokens")]).isEqualTo("3000"); // mock 이 회당 1000 씩
            assertThat(row[header.indexOf("reasoning_tokens")]).isEqualTo("150");
            assertThat(row[header.indexOf("verified_questions")]).isEqualTo("1");
            assertThat(row[header.indexOf("evidence_rejected")]).isEqualTo("0");
        }
        assertThat(result.resolve("questions-1.json")).content().contains("\"questionText\"", "\"options\"");
        assertThat(result.resolve("summary.md"))
                .content()
                .contains("| total_ms |", "성공: 2 / 2", "OPENAI_API_KEY: 사용 안 함 (mock)");
        assertThat(console.toString(StandardCharsets.UTF_8)).contains("예상 호출", "[2/2] success=true");
    }

    @Test
    void section_앱_흐름은_같은_분석_서비스로_돌고_방식과_시작_끝_시각을_남긴다() throws Exception {
        var docs = AnalysisBench.MockFixtures.write(dir);
        var options = AnalysisBench.Options.parse(new String[] {
            "--mock",
            "--guide=" + docs[1],
            "--runs=1",
            "--flow=app",
            "--name=section-app",
            "--out=" + dir.resolve("out"),
            "--env=" + dir.resolve("no-such.env")
        });
        System.setProperty("sona.question.pipeline", "section");
        Path result;
        try {
            result = AnalysisBench.run(options, input("y\n"), new PrintStream(new ByteArrayOutputStream()));
        } finally {
            System.clearProperty("sona.question.pipeline");
        }

        List<String> lines = Files.readAllLines(result.resolve("runs.csv"));
        List<String> header = Arrays.asList(lines.getFirst().split(","));
        var row = lines.get(1).split(",", -1);
        assertThat(row[header.indexOf("pipeline")]).isEqualTo("section");
        assertThat(row[header.indexOf("started_at_kst")]).matches("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d");
        assertThat(row[header.indexOf("finished_at_kst")]).isNotBlank();
        // 테스트 PDF 에는 특약 블록이 없어 문항이 남지 않는다: 앱과 같은 단계에서 같은 이유로 실패하고 약관 분석은 하지 않는다
        assertThat(row[header.indexOf("success")]).isEqualTo("false");
        assertThat(row[header.indexOf("error_reason")]).isEqualTo("NO_VERIFIED_QUESTIONS");
        assertThat(row[header.indexOf("section_scope_ms")]).isNotBlank();
        assertThat(row[header.indexOf("product_analysis_ms")]).isBlank();
        assertThat(result.resolve("log-1.txt")).content().contains("Review analysis timing");
    }

    @Test
    void 확인에서_y_가_아니면_아무것도_실행하지_않는다() throws Exception {
        var docs = AnalysisBench.MockFixtures.write(dir);
        var options = AnalysisBench.Options.parse(new String[] {
            "--mock",
            "--terms=" + docs[0],
            "--guide=" + docs[1],
            "--name=cancelled",
            "--out=" + dir.resolve("out"),
            "--env=" + dir.resolve("no-such.env")
        });

        Path result = AnalysisBench.run(options, input("n\n"), new PrintStream(new ByteArrayOutputStream()));

        assertThat(result).isNull();
        assertThat(dir.resolve("out")).doesNotExist();
    }

    @Test
    void section_방식은_mock_으로_특약_점수와_범위_고르기까지_돌아_결과를_남긴다() throws Exception {
        Path result = SectionBench.run(
                sectionOptions("section-check"),
                Map.of("방식", "section"),
                input("y\n"),
                new PrintStream(new ByteArrayOutputStream()),
                ignored -> SECTION_LINES,
                SectionBench.mockServices());

        List<String> rows = Files.readAllLines(result.resolve("runs.csv"));
        assertThat(rows).hasSize(3);
        List<String> header = Arrays.asList(rows.getFirst().split(","));
        var first = rows.get(1).split(",", -1);
        assertThat(first[header.indexOf("success")]).isEqualTo("true");
        assertThat(first[header.indexOf("always_blocks")]).isEqualTo("3"); // 장 1, 장 2 머리말, 주계약
        assertThat(first[header.indexOf("candidates")]).isEqualTo("1");
        assertThat(first[header.indexOf("excluded_l2")]).isEqualTo("1");
        assertThat(first[header.indexOf("searches")]).isEqualTo("1"); // 특약 1개, 구간 1개
        assertThat(first[header.indexOf("gpt_calls")]).isEqualTo("1"); // 특약 1개 쟁점 판정
        assertThat(first[header.indexOf("input_tokens")]).isEqualTo("3000");
        assertThat(first[header.indexOf("riders_with_issues")]).isEqualTo("1");
        assertThat(first[header.indexOf("selected_riders_chars")]).isEqualTo("1");
        assertThat(result.resolve("scope.json")).content().contains("L2_DUPLICATE", "RIDER_CANDIDATE", "DIVIDEND");
        // 점수 = 2 × 쟁점 종류 1 + 예외 숫자 1("1회"는 문서에 2번)
        assertThat(result.resolve("riders-1.json")).content().contains("\"score\" : 3", "PAYMENT_CONDITION", "1회");
        assertThat(result.resolve("selection-1.json")).content().contains("byChars", "byLength", "무배당암수술특약A(L1)");
        assertThat(result.resolve("summary.md")).content().contains("## 특약별 점수", "| judge_ms |");
        // 3-2: 고른 글(장 1, 장 2 머리말, 주계약, 암수술 L1)에서 "1회"(고른 글 안 1번)가 후보 → 구간 1개만 생성
        assertThat(first[header.indexOf("gen_gpt_segments")]).isEqualTo("1");
        assertThat(first[header.indexOf("gen_candidates")]).isEqualTo("1");
        assertThat(first[header.indexOf("gen_gpt_calls")]).isEqualTo("1");
        assertThat(first[header.indexOf("gen_questions")]).isEqualTo("1");
        assertThat(first[header.indexOf("gen_rejected")]).isEqualTo("0");
        assertThat(result.resolve("generation-1.json")).content().contains("\"answer\" : \"1회\"", "CONSUMER_BELIEF");
    }

    @Test
    void generation_from_이면_생성은_다시_돌리지_않고_3_3_검사_심사_찍기_최종_고르기만_한다() throws Exception {
        Path selection = dir.resolve("selection-1.json");
        Files.writeString(
                selection, "{\"byChars\":{\"riders\":[{\"title\":\"-. 무배당암수술특약A(L1)\",\"score\":3,\"size\":10}]}}");
        Path guide = dir.resolve("summary.pdf");
        Files.write(guide, new byte[] {1});
        var genOptions = AnalysisBench.Options.parse(new String[] {
            "--guide=" + guide, "--runs=1", "--name=gen", "--out=" + dir.resolve("out"), "--selection-from=" + selection
        });
        Path gen = SectionBench.run(
                genOptions,
                Map.of(),
                input("y\n"),
                new PrintStream(new ByteArrayOutputStream()),
                ignored -> SECTION_LINES,
                SectionBench.mockServices());
        var options = AnalysisBench.Options.parse(new String[] {
            "--guide=" + guide,
            "--name=review",
            "--out=" + dir.resolve("out"),
            "--selection-from=" + selection,
            "--generation-from=" + gen.resolve("generation-1.json")
        });
        var console = new ByteArrayOutputStream();

        Path result = ReviewBench.run(
                options,
                Map.of(),
                input("y\n"),
                new PrintStream(console, true, StandardCharsets.UTF_8),
                ignored -> SECTION_LINES,
                SectionBench.mockServices(),
                ReviewBench.mockPersonas(),
                new org.springframework.mock.env.MockEnvironment());

        assertThat(console.toString(StandardCharsets.UTF_8))
                .contains("PLAN33 start=1 afterCode=1 afterMerge=1 judgeGpt=1 guessGptMax=10 importToLocalDb=false");
        List<String> rows = Files.readAllLines(result.resolve("runs.csv"));
        List<String> header = Arrays.asList(rows.getFirst().split(","));
        var first = rows.get(1).split(",", -1);
        assertThat(first[header.indexOf("success")]).as(rows.get(1)).isEqualTo("true");
        assertThat(first[header.indexOf("judge_gpt_calls")]).isEqualTo("1");
        assertThat(result.resolve("final-1.json")).exists();
        assertThat(result.resolve("review-1.json")).content().contains("dropped", "scores", "guesses");
        assertThat(result.resolve("summary.md")).content().contains("## 단계별 남은 문항", "## 최종 문항");
    }

    @Test
    void selection_from_이면_2단계를_다시_돌리지_않고_그_고르기로_질문만_만든다() throws Exception {
        Path selection = dir.resolve("selection-1.json");
        Files.writeString(
                selection, "{\"byChars\":{\"riders\":[{\"title\":\"-. 무배당암수술특약A(L1)\",\"score\":3,\"size\":10}]}}");
        Path guide = dir.resolve("summary.pdf");
        Files.write(guide, new byte[] {1});
        var options = AnalysisBench.Options.parse(new String[] {
            "--guide=" + guide,
            "--runs=1",
            "--name=reuse",
            "--out=" + dir.resolve("out"),
            "--selection-from=" + selection
        });
        var console = new ByteArrayOutputStream();

        Path result = SectionBench.run(
                options,
                Map.of(),
                input("y\n"),
                new PrintStream(console, true, StandardCharsets.UTF_8),
                ignored -> SECTION_LINES,
                SectionBench.mockServices());

        List<String> rows = Files.readAllLines(result.resolve("runs.csv"));
        List<String> header = Arrays.asList(rows.getFirst().split(","));
        var first = rows.get(1).split(",", -1);
        assertThat(console.toString(StandardCharsets.UTF_8))
                .contains(
                        "PLAN3 segments=4 candidates=1 numericCandidates=1 ruleCandidates=0 gptSegments=1 searches=1 gpt=1");
        assertThat(first[header.indexOf("success")]).isEqualTo("true");
        assertThat(first[header.indexOf("gpt_calls")]).isEqualTo("0"); // 쟁점 판정 안 함
        assertThat(first[header.indexOf("gen_gpt_calls")]).isEqualTo("1");
        assertThat(first[header.indexOf("gen_questions")]).isEqualTo("1");
        assertThat(result.resolve("riders-1.json")).doesNotExist();
    }

    @Test
    void section_방식도_확인에서_y_가_아니면_아무것도_실행하지_않는다() throws Exception {
        Path result = SectionBench.run(
                sectionOptions("section-cancel"),
                Map.of(),
                input("n\n"),
                new PrintStream(new ByteArrayOutputStream()),
                ignored -> SECTION_LINES,
                SectionBench.mockServices());

        assertThat(result).isNull();
        assertThat(dir.resolve("out")).doesNotExist();
    }

    private AnalysisBench.Options sectionOptions(String name) throws Exception {
        Path guide = dir.resolve("summary.pdf");
        Files.write(guide, new byte[] {1}); // 경로 확인용. 실제 글은 reader 가 준다
        return AnalysisBench.Options.parse(
                new String[] {"--guide=" + guide, "--runs=2", "--name=" + name, "--out=" + dir.resolve("out")});
    }

    static final List<SectionText.Line> SECTION_LINES = sectionLines();

    private static List<SectionText.Line> sectionLines() {
        List<SectionText.Line> lines = List.of(
                new SectionText.Line(1, "1. 상품의 특이사항 및 보험가입자격요건"),
                new SectionText.Line(1, "가입 나이"),
                new SectionText.Line(2, "2. 보험금 지급사유 및 지급제한사항"),
                new SectionText.Line(2, "-. 무배당우리암보험"),
                new SectionText.Line(3, "-. 무배당암수술특약A(L1)"),
                new SectionText.Line(3, "1회당"),
                new SectionText.Line(4, "-. 무배당암수술특약A(L2)"),
                new SectionText.Line(4, "1회당"),
                new SectionText.Line(5, "3. 계약자배당에 관한 사항"));
        return lines;
    }

    private static ByteArrayInputStream input(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
