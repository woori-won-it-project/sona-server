package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.document.application.analysis.SectionRiderScoring.RiderScore;
import com.sona.api.document.application.analysis.SectionScope.Decision;
import com.sona.api.document.application.analysis.SectionScope.Judged;
import com.sona.api.document.application.analysis.SectionScope.Reason;
import com.sona.api.document.application.analysis.SectionText.Line;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesUsage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/**
 * 측정 도구의 section 방식 (이슈 #84, -Dsona.question.pipeline=section). 상품요약서에서 읽을 범위를 고르고 구간별로 질문을 만든다:
 * 글 추출(PDF 순서) → 블록 나누기 → 빼기·항상 넣기 → 특약 점수(구간 검색 + GPT 쟁점 판정) → 13,000자 고르기(공백 제외)
 * → 3-2 구간별 정답 후보 추출·판례 검색·GPT 질문 생성.
 * --selection-from 이면 2단계(특약 점수)를 다시 돌리지 않고 그 결과의 고른 특약으로 3-2 만 한다.
 * 결과는 bench-results/<이름>/ 에 runs.csv, scope.json, riders-N.json, selection-N.json, generation-N.json, summary.md.
 */
final class SectionBench {
    static final List<String> COLUMNS = List.of(
            "run",
            "success",
            "error_reason",
            "total_ms",
            "extract_ms",
            "split_ms",
            "scope_ms",
            "search_ms",
            "judge_ms",
            "select_ms",
            "pages",
            "blocks",
            "always_blocks",
            "always_chars",
            "always_length",
            "candidates",
            "excluded_l2",
            "excluded_too_long",
            "segments",
            "common_segments",
            "searches",
            "search_failures",
            "gpt_calls",
            "input_tokens",
            "output_tokens",
            "reasoning_tokens",
            "riders_with_issues",
            "selected_riders_chars",
            "selected_total_chars",
            "selected_riders_length",
            "selected_total_length",
            "gen_segments",
            "gen_gpt_segments",
            "gen_candidates",
            "gen_numeric_candidates",
            "gen_rule_candidates",
            "gen_search_ms",
            "gen_ms",
            "gen_search_failures",
            "gen_gpt_calls",
            "gen_input_tokens",
            "gen_output_tokens",
            "gen_reasoning_tokens",
            "gen_questions",
            "gen_q_numeric",
            "gen_q_condition",
            "gen_q_target",
            "gen_rejected");

    private SectionBench() {}

    @FunctionalInterface
    interface Reader {
        List<Line> read(Path pdf) throws IOException;
    }

    /** GPT·판례 검색 부품 (실제 또는 --mock 가짜)과 section 설정 */
    record Services(
            ResponsesClient client,
            DisputeSearchService search,
            String model,
            boolean mock,
            String issueReasoningEffort,
            String generationReasoningEffort,
            Set<String> commonNumbers) {}

    static Set<String> commonNumbers(String setting) {
        return Arrays.stream(setting.split(","))
                .map(SectionSegments::compact)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    static List<Line> readPdf(Path file) throws IOException {
        return SectionText.read(new Pdf(file.getFileName().toString(), Files.readAllBytes(file)), () -> {});
    }

    static Path run(
            AnalysisBench.Options options,
            Map<String, String> conditions,
            InputStream in,
            PrintStream out,
            Reader reader,
            Services services)
            throws IOException {
        var conds = new LinkedHashMap<>(conditions);
        Set<String> reused = options.selectionFrom() == null ? null : selectedTitles(options.selectionFrom());
        if (reused != null) {
            conds.put("2단계 결과 다시 쓰기", options.selectionFrom().toString() + " (특약 " + reused.size() + "개)");
        }
        conds.put("업계 공통 숫자", String.join(",", services.commonNumbers()));
        conds.forEach((k, v) -> out.println("  " + k + ": " + v));

        // 실행 전 예상 호출 수: 문서를 한 번 읽어 GPT 없이 센다
        var preview = SectionScope.judge(SectionBlocks.split(reader.read(options.guide())));
        var previewPlan = SectionRiderScoring.plan(candidates(preview));
        int n = options.runs();
        if (reused == null) {
            out.printf(
                    """
                    section 방식 예상 호출 (반복 %d회):
                      2단계: 특약 후보 %d개, 구간 %d개 중 공통 문구 제외하고 판례 검색 %d회 (임베딩 + DB), GPT(쟁점 판정) 회당 최대 %d회 (병렬 %d)
                      3-2: 고른 뒤 정해짐 (후보 사실이 있는 구간마다 판례 검색 1회 + GPT 1회, 병렬 %d)%s%n""",
                    n,
                    previewPlan.riders().size(),
                    previewPlan.segments().stream().mapToInt(List::size).sum(),
                    previewPlan.searches(),
                    previewPlan.riders().size(),
                    SectionRiderScoring.PARALLEL,
                    SectionQuestionGeneration.PARALLEL,
                    services.mock() ? " (mock: 실제 호출 없음)" : "");
        } else {
            var genPlan =
                    SectionQuestionGeneration.plan(reusedSelection(preview, reused, out), services.commonNumbers());
            int gpt = genPlan.toGenerate().size();
            out.printf(
                    """
                    section 3-2 예상 호출 (반복 %d회, 2단계는 다시 돌리지 않음):
                      구간 %d개, 정답 후보 %d개, 후보가 있어 GPT 를 부를 구간 %d개
                      판례 검색 회당 %d회, GPT(질문 생성) 회당 %d회 → 전체 검색 %d회, GPT %d회 (병렬 %d)%s%n""",
                    n,
                    genPlan.segments().size(),
                    genPlan.candidates(),
                    gpt,
                    gpt,
                    gpt,
                    gpt * n,
                    gpt * n,
                    SectionQuestionGeneration.PARALLEL,
                    services.mock() ? " (mock: 실제 호출 없음)" : "");
            out.printf(
                    "PLAN3 segments=%d candidates=%d numericCandidates=%d ruleCandidates=%d gptSegments=%d searches=%d gpt=%d runs=%d%n",
                    genPlan.segments().size(),
                    genPlan.candidates(),
                    genPlan.numericCandidates(),
                    genPlan.ruleCandidates(),
                    gpt,
                    gpt * n,
                    gpt * n,
                    n);
        }
        out.print("계속할까요? (y/N) ");
        out.flush();
        String answer = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).readLine();
        if (answer == null || !answer.trim().equalsIgnoreCase("y")) {
            out.println("취소했습니다. 호출하지 않았습니다.");
            return null;
        }

        Path dir = options.out().resolve(options.name());
        Files.createDirectories(dir);
        var json = Jackson2ObjectMapperBuilder.json().build().copy().enable(SerializationFeature.INDENT_OUTPUT);
        var mapper = new ObjectMapper();
        var rows = new ArrayList<Map<String, String>>();
        Last last = new Last();
        for (int run = 1; run <= n; run++) {
            var row = new LinkedHashMap<String, String>();
            COLUMNS.forEach(c -> row.put(c, ""));
            row.put("run", String.valueOf(run));
            var usage = new ResponsesUsage();
            var genUsage = new ResponsesUsage();
            try {
                long t0 = System.nanoTime();
                List<Line> lines = reader.read(options.guide());
                long t1 = System.nanoTime();
                var blocks = SectionBlocks.split(lines);
                long t2 = System.nanoTime();
                var scope = SectionScope.judge(blocks);
                long t3 = System.nanoTime();
                last.scope = scope;
                row.put("extract_ms", ms(t0, t1));
                row.put("split_ms", ms(t1, t2));
                row.put("scope_ms", ms(t2, t3));
                row.put(
                        "pages",
                        String.valueOf(lines.isEmpty() ? 0 : lines.getLast().page()));
                row.put("blocks", String.valueOf(blocks.size()));
                row.put(
                        "always_blocks",
                        String.valueOf(scope.with(Decision.ALWAYS).size()));
                row.put("always_chars", String.valueOf(scope.chars(Decision.ALWAYS)));
                row.put("always_length", String.valueOf(scope.length(Decision.ALWAYS)));
                row.put(
                        "candidates",
                        String.valueOf(scope.with(Decision.CANDIDATE).size()));
                row.put("excluded_l2", String.valueOf(scope.count(Reason.L2_DUPLICATE)));
                row.put("excluded_too_long", String.valueOf(scope.count(Reason.TOO_LONG)));

                List<Block> selected;
                long t4 = System.nanoTime();
                if (reused != null) {
                    selected = reusedSelection(scope, reused, out);
                    row.put(
                            "selected_riders_chars",
                            String.valueOf(selected.size()
                                    - scope.with(Decision.ALWAYS).size()));
                    row.put(
                            "selected_total_chars",
                            String.valueOf(selected.stream()
                                    .mapToInt(SectionSelection.SIZE)
                                    .sum()));
                } else {
                    var plan = SectionRiderScoring.plan(candidates(scope));
                    var scores = new SectionRiderScoring(
                                    services.client(),
                                    services.search(),
                                    mapper,
                                    services.model(),
                                    null,
                                    services.issueReasoningEffort())
                            .score(plan, scope.remainingText(), usage);
                    t4 = System.nanoTime();
                    var byChars = SectionSelection.select(
                            scope, scores.riders(), SectionSelection.CHAR_BUDGET, SectionSelection.SIZE);
                    var byLength = SectionSelection.select(
                            scope, scores.riders(), SectionSelection.CHAR_BUDGET, Block::length);
                    last.scores = scores;
                    last.byChars = byChars;
                    last.byLength = byLength;
                    selected = new ArrayList<>(byChars.always());
                    byChars.riders().forEach(r -> selected.add(r.block()));
                    row.put("search_ms", String.valueOf(scores.searchMs()));
                    row.put("judge_ms", String.valueOf(scores.judgeMs()));
                    row.put(
                            "segments",
                            String.valueOf(plan.segments().stream()
                                    .mapToInt(List::size)
                                    .sum()));
                    row.put(
                            "common_segments",
                            String.valueOf(scores.riders().stream()
                                    .mapToInt(RiderScore::commonSegments)
                                    .sum()));
                    row.put("searches", String.valueOf(scores.searches()));
                    row.put("search_failures", String.valueOf(scores.searchFailures()));
                    row.put(
                            "riders_with_issues",
                            String.valueOf(scores.riders().stream()
                                    .filter(RiderScore::hasIssues)
                                    .count()));
                    row.put(
                            "selected_riders_chars",
                            String.valueOf(byChars.riders().size()));
                    row.put("selected_total_chars", String.valueOf(byChars.total()));
                    row.put(
                            "selected_riders_length",
                            String.valueOf(byLength.riders().size()));
                    row.put("selected_total_length", String.valueOf(byLength.total()));
                    json.writeValue(dir.resolve("riders-" + run + ".json").toFile(), ridersJson(scores));
                    json.writeValue(
                            dir.resolve("selection-" + run + ".json").toFile(),
                            Map.of(
                                    "byChars",
                                    selectionJson(byChars, SectionSelection.SIZE),
                                    "byLength",
                                    selectionJson(byLength, Block::length)));
                }
                long t5 = System.nanoTime();
                row.put("select_ms", ms(t4, t5));

                // 3-2 구간별 질문 생성
                var genPlan = SectionQuestionGeneration.plan(selected, services.commonNumbers());
                var generated = new SectionQuestionGeneration(
                                services.client(),
                                services.search(),
                                mapper,
                                services.model(),
                                null,
                                services.generationReasoningEffort())
                        .generate(genPlan, genUsage);
                long t6 = System.nanoTime();
                last.generated = generated;
                last.genPlan = genPlan;
                row.put("gen_segments", String.valueOf(genPlan.segments().size()));
                row.put("gen_gpt_segments", String.valueOf(genPlan.toGenerate().size()));
                row.put("gen_candidates", String.valueOf(genPlan.candidates()));
                row.put("gen_numeric_candidates", String.valueOf(genPlan.numericCandidates()));
                row.put("gen_rule_candidates", String.valueOf(genPlan.ruleCandidates()));
                row.put("gen_search_ms", String.valueOf(generated.searchMs()));
                row.put("gen_ms", String.valueOf(generated.generationMs()));
                row.put("gen_search_failures", String.valueOf(generated.searchFailures()));
                row.put("gen_questions", String.valueOf(generated.questions()));
                row.put(
                        "gen_q_numeric",
                        String.valueOf(generated.questions(SectionQuestionGeneration.QuestionType.NUMERIC)));
                row.put(
                        "gen_q_condition",
                        String.valueOf(generated.questions(SectionQuestionGeneration.QuestionType.CONDITION)));
                row.put(
                        "gen_q_target",
                        String.valueOf(generated.questions(SectionQuestionGeneration.QuestionType.TARGET)));
                row.put("gen_rejected", String.valueOf(generated.rejected()));
                json.writeValue(
                        dir.resolve("generation-" + run + ".json").toFile(), generationJson(genPlan, generated));
                row.put("success", "true");
                row.put("total_ms", ms(t0, t6));
            } catch (IOException | RuntimeException failure) {
                row.put("success", "false");
                row.put("error_reason", failure.getClass().getSimpleName());
            }
            var snapshot = usage.snapshot();
            row.put("gpt_calls", String.valueOf(snapshot.calls()));
            row.put("input_tokens", String.valueOf(snapshot.input()));
            row.put("output_tokens", String.valueOf(snapshot.output()));
            row.put("reasoning_tokens", String.valueOf(snapshot.reasoning()));
            var gen = genUsage.snapshot();
            row.put("gen_gpt_calls", String.valueOf(gen.calls()));
            row.put("gen_input_tokens", String.valueOf(gen.input()));
            row.put("gen_output_tokens", String.valueOf(gen.output()));
            row.put("gen_reasoning_tokens", String.valueOf(gen.reasoning()));
            rows.add(row);
            out.printf(
                    "[%d/%d] success=%s totalMs=%s judgeMs=%s selected=%s(%s) genSegments=%s genGptSegments=%s genCandidates=%s genMs=%s genGptCalls=%s genInputTokens=%s questions=%s rejected=%s %s%n",
                    run,
                    n,
                    row.get("success"),
                    row.get("total_ms"),
                    row.get("judge_ms"),
                    row.get("selected_riders_chars"),
                    row.get("selected_total_chars"),
                    row.get("gen_segments"),
                    row.get("gen_gpt_segments"),
                    row.get("gen_candidates"),
                    row.get("gen_ms"),
                    row.get("gen_gpt_calls"),
                    row.get("gen_input_tokens"),
                    row.get("gen_questions"),
                    row.get("gen_rejected"),
                    row.get("error_reason"));
        }
        AnalysisBench.writeCsv(dir.resolve("runs.csv"), COLUMNS, rows);
        if (last.scope != null) {
            json.writeValue(dir.resolve("scope.json").toFile(), scopeJson(last.scope));
        }
        Files.writeString(dir.resolve("summary.md"), summary(options, conds, rows, last), StandardCharsets.UTF_8);
        out.println("결과: " + dir.toAbsolutePath());
        return dir;
    }

    /** 마지막 회차 결과 (요약용) */
    private static final class Last {
        SectionScope.Result scope;
        SectionRiderScoring.Result scores;
        SectionSelection.Selected byChars;
        SectionSelection.Selected byLength;
        SectionQuestionGeneration.Plan genPlan;
        SectionQuestionGeneration.Result generated;
    }

    static List<Block> candidates(SectionScope.Result scope) {
        return scope.with(Decision.CANDIDATE).stream().map(Judged::block).toList();
    }

    /** 이전 결과의 selection-N.json 에서 공백 제외 기준으로 고른 특약 제목 */
    static Set<String> selectedTitles(Path selection) throws IOException {
        var root = new ObjectMapper().readTree(selection.toFile());
        var titles = new LinkedHashSet<String>();
        root.path("byChars")
                .path("riders")
                .forEach(r -> titles.add(r.path("title").asText()));
        if (titles.isEmpty()) {
            throw new IllegalArgumentException("--selection-from 에 byChars.riders 가 없습니다: " + selection);
        }
        return titles;
    }

    /** 항상 넣기 블록 + 이전 결과에서 고른 특약 (문서 순서) */
    static List<Block> reusedSelection(SectionScope.Result scope, Set<String> titles, PrintStream out) {
        var selected = new ArrayList<Block>();
        var found = new LinkedHashSet<String>();
        for (Judged j : scope.blocks()) {
            if (j.decision() == Decision.ALWAYS) {
                selected.add(j.block());
            } else if (j.decision() == Decision.CANDIDATE
                    && titles.contains(j.block().title())) {
                selected.add(j.block());
                found.add(j.block().title());
            }
        }
        var missing = new LinkedHashSet<>(titles);
        missing.removeAll(found);
        if (!missing.isEmpty()) {
            out.println("경고: 이전 결과의 특약 중 이 문서에서 찾지 못한 것 " + missing.size() + "개: " + missing);
        }
        return selected;
    }

    private static Map<String, Object> generationJson(
            SectionQuestionGeneration.Plan plan, SectionQuestionGeneration.Result result) {
        var m = new LinkedHashMap<String, Object>();
        m.put("segments", plan.segments().size());
        m.put("gptSegments", plan.toGenerate().size());
        m.put("candidates", plan.candidates());
        m.put("questions", result.questions());
        m.put("rejected", result.rejected());
        m.put(
                "segmentsWithoutCandidates",
                plan.segments().stream()
                        .filter(s -> !s.needsGeneration())
                        .map(s -> s.blockTitle() + " | " + firstLine(s.text()))
                        .toList());
        m.put(
                "generated",
                result.segments().stream()
                        .map(r -> {
                            var s = new LinkedHashMap<String, Object>();
                            s.put("blockTitle", r.segment().blockTitle());
                            s.put("firstLine", firstLine(r.segment().text()));
                            s.put(
                                    "chars",
                                    SectionSegments.compact(r.segment().text()).length());
                            s.put("candidates", r.segment().candidates());
                            s.put(
                                    "cases",
                                    r.cases().stream().map(DisputeHit::caseKey).toList());
                            s.put("questions", r.questions());
                            s.put("rejected", r.rejected());
                            s.put("error", r.error());
                            return (Map<String, Object>) s;
                        })
                        .toList());
        return m;
    }

    private static String firstLine(String text) {
        int nl = text.indexOf('\n');
        return nl < 0 ? text : text.substring(0, nl);
    }

    private static List<Map<String, Object>> ridersJson(SectionRiderScoring.Result scores) {
        return scores.riders().stream()
                .map(r -> {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("title", r.block().title());
                    m.put("startPage", r.block().startPage());
                    m.put("endPage", r.block().endPage());
                    m.put("chars", r.block().chars());
                    m.put("length", r.block().length());
                    m.put("segments", r.segments());
                    m.put("commonSegments", r.commonSegments());
                    m.put("searchedSegments", r.searchedSegments().size());
                    m.put(
                            "cases",
                            r.cases().stream()
                                    .map(c -> Map.of(
                                            "caseKey",
                                            c.caseKey(),
                                            "docKind",
                                            c.docKind(),
                                            "title",
                                            c.title(),
                                            "score",
                                            c.score()))
                                    .toList());
                    m.put("issues", r.issues());
                    m.put("rejected", r.rejected());
                    m.put("exceptionNumbers", r.exceptionNumbers());
                    m.put("distinctIssueTypes", r.distinctIssueTypes());
                    m.put("score", r.score());
                    m.put("error", r.error());
                    return (Map<String, Object>) m;
                })
                .toList();
    }

    private static Map<String, Object> selectionJson(SectionSelection.Selected selected, ToIntFunction<Block> size) {
        var m = new LinkedHashMap<String, Object>();
        m.put("total", selected.total());
        m.put("ridersTotal", selected.ridersTotal());
        m.put(
                "always",
                selected.always().stream()
                        .map(b -> Map.of("title", b.title(), "size", size.applyAsInt(b)))
                        .toList());
        m.put(
                "riders",
                selected.riders().stream()
                        .map(r -> Map.of(
                                "title", r.block().title(), "score", r.score(), "size", size.applyAsInt(r.block())))
                        .toList());
        return m;
    }

    private static List<Map<String, Object>> scopeJson(SectionScope.Result scope) {
        return scope.blocks().stream()
                .map(j -> {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("kind", j.block().kind());
                    m.put("chapter", j.block().chapter());
                    m.put("title", j.block().title());
                    m.put("startPage", j.block().startPage());
                    m.put("endPage", j.block().endPage());
                    m.put("chars", j.block().chars());
                    m.put("length", j.block().length());
                    m.put("decision", j.decision());
                    m.put("reason", j.reason());
                    return (Map<String, Object>) m;
                })
                .toList();
    }

    static String table(SectionScope.Result scope) {
        var sb = new StringBuilder("\n| 판정 | 이유 | 종류 | 쪽 | 글자(공백 제외) | 제목 |\n|---|---|---|---|---|---|\n");
        for (Judged j : scope.blocks()) {
            var b = j.block();
            sb.append("| ")
                    .append(j.decision())
                    .append(" | ")
                    .append(j.reason())
                    .append(" | ")
                    .append(b.kind())
                    .append(" | ")
                    .append(pages(b))
                    .append(" | ")
                    .append(b.chars())
                    .append(" | ")
                    .append(b.title().replace("|", "/"))
                    .append(" |\n");
        }
        return sb.toString();
    }

    static String riderTable(
            SectionRiderScoring.Result scores, SectionSelection.Selected byChars, SectionSelection.Selected byLength) {
        var inChars = byChars.riders().stream().map(RiderScore::block).toList();
        var inLength = byLength.riders().stream().map(RiderScore::block).toList();
        var sb = new StringBuilder(
                "\n| 특약 | 쪽 | 글자(공백 제외/포함) | 구간(공통/검색) | 사례 | 쟁점 종류 | 확인된 쟁점/버린 쟁점 | 예외 숫자 | 점수 | 고름(공백 제외) | 고름(공백 포함) |\n"
                        + "|---|---|---|---|---|---|---|---|---|---|---|\n");
        scores.riders().stream()
                .sorted((a, b) -> Integer.compare(b.score(), a.score()))
                .forEach(r -> sb.append("| ")
                        .append(r.block().title().replace("|", "/"))
                        .append(" | ")
                        .append(pages(r.block()))
                        .append(" | ")
                        .append(r.block().chars())
                        .append("/")
                        .append(r.block().length())
                        .append(" | ")
                        .append(r.segments())
                        .append("(")
                        .append(r.commonSegments())
                        .append("/")
                        .append(r.searchedSegments().size())
                        .append(") | ")
                        .append(r.cases().size())
                        .append(" | ")
                        .append(r.issues().stream()
                                .map(i -> i.type().name())
                                .distinct()
                                .collect(Collectors.joining(",")))
                        .append(" | ")
                        .append(r.issues().size())
                        .append("/")
                        .append(r.rejected().size())
                        .append(" | ")
                        .append(String.join(",", r.exceptionNumbers()))
                        .append(" | ")
                        .append(r.score())
                        .append(r.error() == null ? "" : " (" + r.error() + ")")
                        .append(" | ")
                        .append(inChars.contains(r.block()) ? "O" : "")
                        .append(" | ")
                        .append(inLength.contains(r.block()) ? "O" : "")
                        .append(" |\n"));
        return sb.toString();
    }

    private static String generationTable(SectionQuestionGeneration.Result generated) {
        var sb = new StringBuilder("\n| 블록 | 구간 첫 줄 | 후보 | 사례 | 만든 질문 | 버린 질문(이유) |\n|---|---|---|---|---|---|\n");
        for (var r : generated.segments()) {
            sb.append("| ")
                    .append(r.segment().blockTitle().replace("|", "/"))
                    .append(" | ")
                    .append(firstLine(r.segment().text()).replace("|", "/"))
                    .append(" | ")
                    .append(r.segment().candidates().size())
                    .append(" | ")
                    .append(r.cases().size())
                    .append(" | ")
                    .append(r.questions().size())
                    .append(" | ")
                    .append(r.rejected().size())
                    .append(
                            r.rejected().isEmpty()
                                    ? ""
                                    : " ("
                                            + r.rejected().stream()
                                                    .map(SectionQuestionGeneration.Rejected::reason)
                                                    .collect(Collectors.joining(","))
                                            + ")")
                    .append(r.error() == null ? "" : " 오류 " + r.error())
                    .append(" |\n");
        }
        return sb.toString();
    }

    private static String summary(
            AnalysisBench.Options options, Map<String, String> conditions, List<Map<String, String>> rows, Last last) {
        var sb = new StringBuilder("# 분석 범위 고르기·구간별 질문 생성 (section 방식): ")
                .append(options.name())
                .append("\n\n- 실행: ")
                .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
                .append('\n');
        conditions.forEach(
                (k, v) -> sb.append("- ").append(k).append(": ").append(v).append('\n'));
        long ok = rows.stream().filter(r -> "true".equals(r.get("success"))).count();
        sb.append("- 성공: ").append(ok).append(" / ").append(rows.size()).append("\n\n");
        sb.append(AnalysisBench.statsTable(rows, COLUMNS.subList(3, COLUMNS.size())));
        if (last.generated != null) {
            Map<String, Long> rejected = last.generated.segments().stream()
                    .flatMap(r -> r.rejected().stream())
                    .collect(Collectors.groupingBy(
                            SectionQuestionGeneration.Rejected::reason, LinkedHashMap::new, Collectors.counting()));
            sb.append("\n## 3-2 구간별 질문 생성 (마지막 회차)\n\n- 구간 ")
                    .append(last.genPlan.segments().size())
                    .append("개, 정답 후보 ")
                    .append(last.genPlan.candidates())
                    .append("개, GPT 부른 구간 ")
                    .append(last.genPlan.toGenerate().size())
                    .append("개, 만든 질문 ")
                    .append(last.generated.questions())
                    .append("개, 코드 확인에서 버린 질문 ")
                    .append(last.generated.rejected())
                    .append("개 ")
                    .append(rejected.isEmpty() ? "" : rejected.toString())
                    .append('\n')
                    .append(generationTable(last.generated));
        }
        if (last.scores != null) {
            sb.append("\n## 고른 범위 (마지막 회차, 한도 ")
                    .append(SectionSelection.CHAR_BUDGET)
                    .append("자, 공백 제외 기준 확정)\n\n- 특약 ")
                    .append(last.byChars.riders().size())
                    .append("개, 전체 ")
                    .append(last.byChars.total())
                    .append("자 (특약 ")
                    .append(last.byChars.ridersTotal())
                    .append("자). 참고: 공백 포함 기준이면 특약 ")
                    .append(last.byLength.riders().size())
                    .append("개, ")
                    .append(last.byLength.total())
                    .append("자\n");
            sb.append("\n## 특약별 점수 (마지막 회차, 점수 순)\n").append(riderTable(last.scores, last.byChars, last.byLength));
        }
        if (last.scope != null) {
            sb.append("\n## 블록 판정\n").append(table(last.scope));
        }
        return sb.toString();
    }

    private static String pages(Block b) {
        return b.startPage() + (b.endPage() == b.startPage() ? "" : "-" + b.endPage());
    }

    private static String ms(long from, long to) {
        return String.valueOf((to - from) / 1_000_000);
    }

    /**
     * --mock: 사례 1건을 돌려주는 검색과, 가짜 GPT. 쟁점 판정에는 특약 머리 줄을 쟁점 문구로, 질문 생성에는 첫 후보 숫자를 정답으로 하는 질문 1개를
     * 돌려준다
     */
    static Services mockServices() {
        var hit = new DisputeHit(
                1L,
                "Cmock",
                com.sona.api.dispute.search.DocKind.CASE,
                "모의 분쟁 자료",
                "https://example.invalid/mock",
                0.9,
                1L,
                "모의 근거",
                null,
                null,
                "모의 쟁점",
                null,
                null);
        ResponsesClient client = request -> {
            if (request.usage() != null) {
                request.usage().addCall();
                request.usage().addTokens(3000, 100, 20);
            }
            String text = ((ResponsesClient.Text) request.content().getFirst()).text();
            if (request.schemaName().equals(SectionQuestionReview.SCHEMA_NAME)) {
                var sb = new StringBuilder("{");
                for (String f : List.of("clarity", "evidence", "dispute", "importance", "noLeading")) {
                    sb.append(sb.length() > 1 ? "," : "")
                            .append('"')
                            .append(f)
                            .append("\":{\"score\":4,\"reason\":\"모의\"}");
                }
                return new ResponsesClient.Completed(sb.append('}').toString());
            }
            if (request.schemaName().equals(SectionQuestionGeneration.SCHEMA_NAME)) {
                return new ResponsesClient.Completed(mockQuestion(text));
            }
            if (request.schemaName().equals(SectionOptionRewrite.SCHEMA_NAME)) {
                return new ResponsesClient.Completed(mockRewrite(text));
            }
            String header = text.lines().skip(1).findFirst().orElse("");
            return new ResponsesClient.Completed(
                    "{\"issues\":[{\"caseKey\":\"Cmock\",\"issueType\":\"PAYMENT_CONDITION\",\"riderQuote\":\""
                            + escape(header) + "\"}]}");
        };
        return new Services(client, query -> List.of(hit), "mock", true, null, null, Set.of("90일"));
    }

    private static String mockQuestion(String input) {
        String line =
                input.lines().filter(l -> l.startsWith("- 숫자: ")).findFirst().orElse("- 숫자: 1회 | 문장: 1회");
        String answer = line.substring("- 숫자: ".length(), line.indexOf(" | ")).split(", ")[0];
        String sentence = line.substring(line.indexOf(" | 문장: ") + " | 문장: ".length());
        String unit = SectionAnswerCandidates.unit(answer);
        // 오답은 정답 숫자 +1, +2 (보기 길이 균형 검사에 걸리지 않게 자릿수를 비슷하게)
        long base = Long.parseLong(
                answer.replaceAll("[^\\d].*$", "").replace(",", "").isEmpty()
                        ? "1"
                        : answer.replaceAll("^([\\d,]+).*$", "$1").replace(",", ""));
        String other1 = (base + 1) + unit;
        String other2 = (base + 2) + unit;
        return "{\"questions\":[{\"type\":\"NUMERIC\",\"questionText\":\"모의 질문\",\"answer\":\"" + escape(answer)
                + "\",\"options\":[{\"value\":\"" + escape(answer)
                + "\",\"kind\":\"ANSWER\",\"correct\":true,\"critical\":false},{\"value\":\"" + escape(other1)
                + "\",\"kind\":\"CONSUMER_BELIEF\",\"correct\":false,\"critical\":true},{\"value\":\"" + escape(other2)
                + "\",\"kind\":\"OTHER_TARGET\",\"correct\":false,\"critical\":false}],\"answerReason\":\"모의\","
                + "\"evidenceSentence\":\"" + escape(sentence) + "\",\"evidenceQuote\":\"" + escape(sentence)
                + "\",\"caseKeys\":[\"Cmock\"]}]}";
    }

    /** 다시 쓰기: 정답 숫자 +5, +7 (같은 단위) */
    static String mockRewrite(String input) {
        String answer = input.lines()
                .filter(l -> l.startsWith("정답: "))
                .findFirst()
                .orElse("정답: 1회")
                .substring("정답: ".length());
        String unit = SectionAnswerCandidates.unit(answer);
        String digits = answer.replaceAll("^([\\d,]+).*$", "$1").replace(",", "");
        long base = digits.chars().allMatch(Character::isDigit) && !digits.isEmpty() ? Long.parseLong(digits) : 1;
        return "{\"options\":[{\"kind\":\"CONSUMER_BELIEF\",\"value\":\"" + escape((base + 5) + unit)
                + "\",\"critical\":true},{\"kind\":\"OTHER_TARGET\",\"value\":\"" + escape((base + 7) + unit)
                + "\",\"critical\":false}]}";
    }

    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
