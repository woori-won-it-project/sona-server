package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Option;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.OptionKind;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Question;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.QuestionType;
import com.sona.api.document.application.analysis.SectionQuestionReview.CaseInfo;
import com.sona.api.document.application.analysis.SectionQuestionReview.Drop;
import com.sona.api.document.application.analysis.SectionQuestionReview.Item;
import com.sona.api.document.application.analysis.SectionQuestionReview.Reviewed;
import com.sona.api.document.application.analysis.SectionText.Line;
import com.sona.api.global.llm.LlmMetrics;
import com.sona.api.global.llm.LlmRetry;
import com.sona.api.global.llm.OpenAiLlmClient;
import com.sona.api.global.llm.PromptTemplates;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.persona.ai.LlmPersonaAi;
import com.sona.api.persona.ai.PersonaAi;
import com.sona.api.persona.ai.PersonaAi.PersonaAnswer;
import com.sona.api.persona.application.PersonaCard;
import com.sona.api.persona.domain.AgeGroup;
import com.sona.api.persona.domain.Disposition;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.domain.Persona;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.BeanUtils;
import org.springframework.core.env.Environment;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 측정 도구 3-3 (이슈 #84): 3-2 결과(--generation-from)를 읽어 생성은 다시 돌리지 않고
 * 코드 검사 → 합치기·정답 노출 → 품질 심사(GPT) → 찍기 검사(페르소나 10회) → 최종 8~10개 고르기.
 * 결과: bench-results/<이름>/review-1.json, final-1.json, runs.csv, summary.md. --import-to-local-db 면 최종 문항을 로컬 DB 에도 넣는다.
 */
final class ReviewBench {
    static final List<String> COLUMNS = List.of(
            "run",
            "success",
            "error_reason",
            "total_ms",
            "start",
            "after_code",
            "after_merge",
            "after_judge",
            "after_guess",
            "final",
            "final_numeric",
            "final_condition",
            "final_target",
            "judge_ms",
            "guess_ms",
            "judge_gpt_calls",
            "judge_input_tokens",
            "judge_output_tokens",
            "judge_reasoning_tokens",
            "guess_gpt_calls",
            "guess_input_tokens",
            "guess_output_tokens");

    private ReviewBench() {}

    /** 찍기 검사 부품: 페르소나 답변, 답변용 카드 목록, 그 호출의 토큰을 셀 메트릭 */
    record Personas(PersonaAi ai, List<String> cards, SimpleMeterRegistry registry) {}

    static Personas realPersonas(Environment env) {
        var registry = new SimpleMeterRegistry();
        var llm = new OpenAiLlmClient(
                env.getProperty("OPENAI_API_KEY", ""),
                env.getProperty("sona.llm.model", "gpt-6-luna"),
                new LlmMetrics(registry, env));
        var jdbc = new JdbcTemplate(LocalDb.dataSource(env));
        List<String> cards = jdbc.query(
                "SELECT age, age_group, prompt, financial_literacy, disposition FROM personas WHERE age IS NOT NULL ORDER BY id",
                (rs, i) -> {
                    Persona p = BeanUtils.instantiateClass(Persona.class);
                    ReflectionTestUtils.setField(p, "age", rs.getInt("age"));
                    ReflectionTestUtils.setField(p, "ageGroup", AgeGroup.valueOf(rs.getString("age_group")));
                    ReflectionTestUtils.setField(p, "prompt", rs.getString("prompt"));
                    ReflectionTestUtils.setField(
                            p, "financialLiteracy", FinancialLiteracy.valueOf(rs.getString("financial_literacy")));
                    ReflectionTestUtils.setField(p, "disposition", Disposition.valueOf(rs.getString("disposition")));
                    return PersonaCard.forAnswer(p);
                });
        if (cards.isEmpty()) {
            throw new IllegalStateException("로컬 DB 에 페르소나(나이 있는 고정 패널)가 없습니다");
        }
        return new Personas(new LlmPersonaAi(llm, new PromptTemplates(), new LlmRetry(registry)), cards, registry);
    }

    /** --mock: 늘 A 를 고르는 페르소나 */
    static Personas mockPersonas() {
        PersonaAi ai = new PersonaAi() {
            @Override
            public List<PersonaAnswer> answer(String card, String memo, List<PersonaAi.QuestionWithOptions> questions) {
                return questions.stream()
                        .map(q -> new PersonaAnswer(q.questionId(), "A", "모의"))
                        .toList();
            }

            @Override
            public List<GeneratedOptions> generateOptions(String guideText, List<QuestionBrief> questions) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<String> extractHardTerms(String guideText) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String agentTalk(String guideText) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Memo writeMemo(String personaCard, String pathName, String seenText, int memoBudget) {
                throw new UnsupportedOperationException();
            }
        };
        return new Personas(ai, List.of("모의 카드"), new SimpleMeterRegistry());
    }

    static Path run(
            AnalysisBench.Options options,
            Map<String, String> conditions,
            InputStream in,
            PrintStream out,
            SectionBench.Reader reader,
            SectionBench.Services services,
            Personas personas,
            Environment env)
            throws IOException {
        var conds = new LinkedHashMap<>(conditions);
        conds.put("3-2 결과 다시 쓰기", options.generationFrom().toString());
        conds.put("고르기 다시 쓰기", options.selectionFrom().toString());
        conds.put("찍기 검사 페르소나", personas.cards().size() + "명 중 회차마다 무작위");
        conds.forEach((k, v) -> out.println("  " + k + ": " + v));

        var items = readItems(options.generationFrom());
        var code = SectionQuestionReview.codeChecks(items, services.commonNumbers());
        var merged = SectionQuestionReview.merge(code.kept());
        out.printf(
                """
                section 3-3 예상 호출 (생성은 다시 돌리지 않음):
                  3-2 문항 %d개 → 코드 검사 후 %d개 → 합치기·정답 노출 후 %d개
                  품질 심사 GPT %d회 (병렬 %d), 찍기 검사 페르소나 GPT 최대 %d회 (병렬, 심사 통과 문항을 회차마다 한 번에)%s%n""",
                items.size(),
                code.kept().size(),
                merged.kept().size(),
                merged.kept().size(),
                SectionQuestionReview.PARALLEL,
                SectionQuestionReview.GUESS_TRIALS,
                services.mock() ? " (mock: 실제 호출 없음)" : "");
        out.printf(
                "PLAN33 start=%d afterCode=%d afterMerge=%d judgeGpt=%d guessGptMax=%d importToLocalDb=%s%n",
                items.size(),
                code.kept().size(),
                merged.kept().size(),
                merged.kept().size(),
                SectionQuestionReview.GUESS_TRIALS,
                options.importToLocalDb());
        if (options.importToLocalDb()) {
            try {
                var target = LocalDb.requireLocal(env); // 호출 전에 거부
                out.println("DB 접속 대상(--import-to-local-db): " + target);
                out.println("DBTARGET " + target);
            } catch (IllegalStateException refused) {
                out.println(refused.getMessage());
                out.println("DBTARGET REFUSED");
                return null;
            }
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
        var row = new LinkedHashMap<String, String>();
        COLUMNS.forEach(c -> row.put(c, ""));
        row.put("run", "1");
        var usage = new ResponsesUsage();
        long t0 = System.nanoTime();
        Map<String, Object> report = new LinkedHashMap<>();
        try {
            var dropped = new ArrayList<Drop>();
            dropped.addAll(code.dropped());
            dropped.addAll(merged.dropped());
            // 품질 심사
            long j0 = System.nanoTime();
            var judge = new SectionQuestionReview.Judge(
                    services.client(),
                    new ObjectMapper(),
                    services.model(),
                    null,
                    env.getProperty("sona.question.section.review-reasoning-effort", ""));
            var caseLookup = services.mock() ? mockCases() : localCases(env);
            var scores = judge.judge(merged.kept(), caseLookup, usage, dropped);
            var passed = new ArrayList<Item>();
            for (Item item : merged.kept()) {
                var s = scores.get(item.id());
                if (s == null) {
                    continue;
                }
                String reason = SectionQuestionReview.scoreProblem(s);
                if (reason == null) {
                    passed.add(item);
                } else {
                    dropped.add(new Drop(item.id(), "JUDGE", reason));
                }
            }
            long j1 = System.nanoTime();
            // 찍기 검사
            var guesses = passed.isEmpty()
                    ? Map.<Integer, SectionQuestionReview.Guess>of()
                    : SectionQuestionReview.guess(passed, personas.ai(), personas.cards(), 20261202L);
            long g1 = System.nanoTime();
            var reviewed = new ArrayList<Reviewed>();
            for (Item item : passed) {
                var g = guesses.get(item.id());
                if (g.rate() > SectionQuestionReview.MAX_GUESS_RATE) {
                    dropped.add(new Drop(item.id(), "GUESS", "GUESSABLE"));
                } else {
                    reviewed.add(new Reviewed(item, scores.get(item.id()), g));
                }
            }
            var chosen = SectionQuestionReview.select(reviewed);

            // 페르소나가 읽는 글 = 고른 글, 근거 쪽 찾기
            List<Line> lines = reader.read(options.guide());
            var scope = SectionScope.judge(SectionBlocks.split(lines));
            var selected =
                    SectionBench.reusedSelection(scope, SectionBench.selectedTitles(options.selectionFrom()), out);
            var finalJson = finalJson(chosen, selected, lines);
            json.writeValue(dir.resolve("final-1.json").toFile(), finalJson);

            report.put("dropped", dropped);
            report.put(
                    "scores",
                    scores.entrySet().stream()
                            .collect(Collectors.toMap(e -> String.valueOf(e.getKey()), Map.Entry::getValue)));
            report.put(
                    "guesses",
                    guesses.entrySet().stream()
                            .collect(Collectors.toMap(e -> String.valueOf(e.getKey()), Map.Entry::getValue)));
            report.put("items", items);
            json.writeValue(dir.resolve("review-1.json").toFile(), report);

            row.put("success", "true");
            row.put("start", String.valueOf(items.size()));
            row.put("after_code", String.valueOf(code.kept().size()));
            row.put("after_merge", String.valueOf(merged.kept().size()));
            row.put("after_judge", String.valueOf(passed.size()));
            row.put("after_guess", String.valueOf(reviewed.size()));
            row.put("final", String.valueOf(chosen.size()));
            row.put("final_numeric", String.valueOf(count(chosen, QuestionType.NUMERIC)));
            row.put("final_condition", String.valueOf(count(chosen, QuestionType.CONDITION)));
            row.put("final_target", String.valueOf(count(chosen, QuestionType.TARGET)));
            row.put("judge_ms", String.valueOf((j1 - j0) / 1_000_000));
            row.put("guess_ms", String.valueOf((g1 - j1) / 1_000_000));
            var u = usage.snapshot();
            row.put("judge_gpt_calls", String.valueOf(u.calls()));
            row.put("judge_input_tokens", String.valueOf(u.input()));
            row.put("judge_output_tokens", String.valueOf(u.output()));
            row.put("judge_reasoning_tokens", String.valueOf(u.reasoning()));
            row.put("guess_gpt_calls", String.valueOf(calls(personas.registry())));
            row.put("guess_input_tokens", String.valueOf(tokens(personas.registry(), "input")));
            row.put("guess_output_tokens", String.valueOf(tokens(personas.registry(), "output")));
            row.put("total_ms", String.valueOf((System.nanoTime() - t0) / 1_000_000));
            Files.writeString(
                    dir.resolve("summary.md"),
                    summary(options, conds, row, dropped, chosen, guesses, scores),
                    StandardCharsets.UTF_8);
            if (options.importToLocalDb()) {
                long reviewId = LocalDbImport.run(env, options.name(), finalJson, out);
                out.println("로컬 DB 에 넣었습니다: reviewId=" + reviewId);
                row.put("error_reason", "local reviewId=" + reviewId);
            }
        } catch (IOException | RuntimeException failure) {
            row.put("success", "false");
            row.put("error_reason", failure.getClass().getSimpleName() + ": " + failure.getMessage());
        }
        AnalysisBench.writeCsv(dir.resolve("runs.csv"), COLUMNS, List.of(row));
        out.printf(
                "REVIEW start=%s code=%s merge=%s judge=%s guess=%s final=%s judgeMs=%s guessMs=%s judgeInput=%s guessInput=%s success=%s %s%n",
                row.get("start"),
                row.get("after_code"),
                row.get("after_merge"),
                row.get("after_judge"),
                row.get("after_guess"),
                row.get("final"),
                row.get("judge_ms"),
                row.get("guess_ms"),
                row.get("judge_input_tokens"),
                row.get("guess_input_tokens"),
                row.get("success"),
                row.get("error_reason"));
        out.println("결과: " + dir.toAbsolutePath());
        return dir;
    }

    /** 3-2 결과의 문항을 순서대로 읽는다 (id 1부터) */
    static List<Item> readItems(Path generation) throws IOException {
        JsonNode root = new ObjectMapper().readTree(generation.toFile());
        var items = new ArrayList<Item>();
        for (JsonNode segment : root.path("generated")) {
            String target = segment.path("blockTitle").asText();
            for (JsonNode q : segment.path("questions")) {
                var options = new ArrayList<Option>();
                q.path("options")
                        .forEach(o -> options.add(new Option(
                                o.path("value").asText(),
                                OptionKind.valueOf(o.path("kind").asText()),
                                o.path("correct").asBoolean(),
                                o.path("critical").asBoolean())));
                var keys = new ArrayList<String>();
                q.path("caseKeys").forEach(k -> keys.add(k.asText()));
                items.add(new Item(
                        items.size() + 1,
                        target,
                        new Question(
                                QuestionType.valueOf(q.path("type").asText()),
                                q.path("questionText").asText(),
                                q.path("answer").asText(),
                                List.copyOf(options),
                                q.path("answerReason").asText(),
                                q.path("evidenceSentence").asText(),
                                q.path("evidenceQuote").asText(),
                                List.copyOf(keys))));
            }
        }
        return items;
    }

    /** 최종 문항: DB 모양(questions·options·evidences) + 칸 없는 값(type·심사 점수·찍기율)·페르소나가 읽는 글 */
    static Map<String, Object> finalJson(List<Reviewed> chosen, List<Block> selected, List<Line> lines) {
        var out = new LinkedHashMap<String, Object>();
        var questions = new ArrayList<Map<String, Object>>();
        int n = 0;
        for (Reviewed r : chosen) {
            n++;
            Question q = r.item().question();
            var options = new ArrayList<>(q.options());
            Collections.shuffle(options, new Random(n)); // 정답 위치가 늘 같지 않게 (서비스와 같은 방식)
            var optionRows = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < options.size(); i++) {
                var o = options.get(i);
                optionRows.add(row(
                        "option_key", String.valueOf((char) ('A' + i)),
                        "option_text", o.value(),
                        "is_correct", o.correct(),
                        "is_critical", o.critical(),
                        "kind", o.kind()));
            }
            var evidences = new ArrayList<Map<String, Object>>();
            evidences.add(row(
                    "source_page", page(q.evidenceQuote(), lines),
                    "evidence_text", "[상품설명서 근거]\n" + q.evidenceSentence(),
                    "evidence_quote", q.evidenceQuote()));
            for (String key : q.caseKeys()) {
                evidences.add(row("case_key", key));
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("order", n);
            m.put("type", q.type());
            m.put("target", r.item().target());
            m.put("question_text", q.questionText());
            m.put("generation_reason", q.answerReason());
            m.put("key_phrases", q.evidenceQuote());
            m.put("answer", q.answer());
            m.put("options", optionRows);
            m.put("evidences", evidences);
            m.put("scores", r.scores());
            m.put("scoreTotal", r.scores().total());
            m.put("guess", r.guess());
            m.put("sourceItemId", r.item().id());
            questions.add(m);
        }
        out.put("questions", questions);
        out.put(
                "readingText",
                selected.stream()
                        .map(b -> row(
                                "title", b.title(),
                                "start_page", b.startPage(),
                                "end_page", b.endPage(),
                                "content", b.text()))
                        .toList());
        out.put(
                "readingChars",
                selected.stream().mapToInt(SectionSelection.SIZE).sum());
        return out;
    }

    private static Map<String, Object> row(Object... kv) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /** 근거 문구가 시작하는 쪽 (공백 무시). 못 찾으면 null */
    static Integer page(String quote, List<Line> lines) {
        String target = SectionSegments.compact(quote);
        if (target.isEmpty()) {
            return null;
        }
        var whole = new StringBuilder();
        var pageAt = new ArrayList<Integer>();
        for (Line line : lines) {
            String c = SectionSegments.compact(line.text());
            whole.append(c);
            for (int i = 0; i < c.length(); i++) {
                pageAt.add(line.page());
            }
        }
        int at = whole.indexOf(target);
        return at < 0 ? null : pageAt.get(at);
    }

    private static long count(List<Reviewed> list, QuestionType type) {
        return list.stream().filter(r -> r.item().question().type() == type).count();
    }

    static long calls(SimpleMeterRegistry registry) {
        return registry.find("sona.llm.calls").timers().stream()
                .mapToLong(t -> t.count())
                .sum();
    }

    static long tokens(SimpleMeterRegistry registry, String type) {
        return (long) registry.find("sona.llm.tokens").tag("type", type).counters().stream()
                .mapToDouble(c -> c.count())
                .sum();
    }

    static Function<String, CaseInfo> mockCases() {
        return key -> new CaseInfo(key, "모의 사례", "모의 주장", "모의 쟁점", "모의 판단");
    }

    /** 로컬 DB 의 분쟁 사례 (caseKey = 종류 앞글자 C/S/D + source_key) */
    static Function<String, CaseInfo> localCases(Environment env) {
        var jdbc = new JdbcTemplate(LocalDb.dataSource(env));
        var cache = new java.util.concurrent.ConcurrentHashMap<String, CaseInfo>();
        return key -> cache.computeIfAbsent(key, k -> {
            String kind = switch (k.charAt(0)) {
                case 'C' -> "CASE";
                case 'S' -> "STANDARD";
                case 'D' -> "DECISION";
                default -> null;
            };
            if (kind == null) {
                return null;
            }
            var rows = jdbc.query(
                    "SELECT title, complaint, dispute_issue, decision_reason FROM dispute_case WHERE doc_kind = ? AND source_key = ? LIMIT 1",
                    (rs, i) -> new CaseInfo(
                            k,
                            rs.getString("title"),
                            rs.getString("complaint"),
                            rs.getString("dispute_issue"),
                            rs.getString("decision_reason")),
                    kind,
                    k.substring(1));
            return rows.isEmpty() ? null : rows.getFirst();
        });
    }

    private static String summary(
            AnalysisBench.Options options,
            Map<String, String> conditions,
            Map<String, String> row,
            List<Drop> dropped,
            List<Reviewed> chosen,
            Map<Integer, SectionQuestionReview.Guess> guesses,
            Map<Integer, SectionQuestionReview.Scores> scores) {
        var sb = new StringBuilder("# 3-3 문항 검사·심사·찍기·최종 고르기: ")
                .append(options.name())
                .append("\n\n- 실행: ")
                .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
                .append('\n');
        conditions.forEach(
                (k, v) -> sb.append("- ").append(k).append(": ").append(v).append('\n'));
        sb.append("\n## 단계별 남은 문항\n\n")
                .append(row.get("start"))
                .append(" → 코드 ")
                .append(row.get("after_code"))
                .append(" → 합치기 ")
                .append(row.get("after_merge"))
                .append(" → 심사 ")
                .append(row.get("after_judge"))
                .append(" → 찍기 ")
                .append(row.get("after_guess"))
                .append(" → 최종 ")
                .append(row.get("final"))
                .append("\n\n## 탈락 이유별\n\n");
        Map<String, Long> byReason = dropped.stream()
                .collect(Collectors.groupingBy(
                        d -> d.stage() + "/" + d.reason(), LinkedHashMap::new, Collectors.counting()));
        byReason.forEach(
                (k, v) -> sb.append("- ").append(k).append(": ").append(v).append('\n'));
        sb.append(
                "\n## 최종 문항\n\n| # | 유형 | 대상 | 질문 | 정답 | 심사(명확·근거·분쟁·중요·유도없음=합) | 찍기율 | 난이도 |\n|---|---|---|---|---|---|---|---|\n");
        int n = 0;
        for (Reviewed r : chosen) {
            n++;
            var s = r.scores();
            sb.append("| ")
                    .append(n)
                    .append(" | ")
                    .append(r.item().question().type())
                    .append(" | ")
                    .append(r.item().target().replace("|", "/"))
                    .append(" | ")
                    .append(r.item().question().questionText().replace("|", "/"))
                    .append(" | ")
                    .append(r.item().question().answer().replace("|", "/"))
                    .append(" | ")
                    .append(s.clarity().score())
                    .append("·")
                    .append(s.evidence().score())
                    .append("·")
                    .append(s.dispute().score())
                    .append("·")
                    .append(s.importance().score())
                    .append("·")
                    .append(s.noLeading().score())
                    .append("=")
                    .append(s.total())
                    .append(" | ")
                    .append(Math.round(r.guess().rate() * 100))
                    .append("% | ")
                    .append(r.guess().difficulty())
                    .append(" |\n");
        }
        sb.append("\n## 시간·토큰\n\n");
        for (String c : COLUMNS.subList(13, COLUMNS.size())) {
            sb.append("- ").append(c).append(": ").append(row.get(c)).append('\n');
        }
        sb.append("\n(심사 점수: 문항 ")
                .append(scores.size())
                .append("개, 찍기 검사: 문항 ")
                .append(guesses.size())
                .append("개)\n");
        return sb.toString();
    }

    /**
     * 로컬 DB 연결 (local 프로필과 같은 .env 값). 로컬 docker compose 의 postgres 만 허용한다: host 가 localhost/127.0.0.1 이고 port 가
     * {@value #LOCAL_PORT} 일 때만. SSM 터널(localhost:15432 운영, 15433 개발 RDS)도 localhost 이므로 host 만 보면 안 된다.
     */
    static final class LocalDb {
        static final int LOCAL_PORT = 5432;
        private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1");
        private static final java.util.regex.Pattern JDBC_URL =
                java.util.regex.Pattern.compile("^jdbc:postgresql://([^:/]+)(?::(\\d+))?/([^?]+).*$");

        private LocalDb() {}

        /** 접속 대상 (host, port, db 이름) */
        record Target(String host, int port, String database) {
            String url() {
                return "jdbc:postgresql://%s:%d/%s".formatted(host, port, database);
            }

            @Override
            public String toString() {
                return host + ":" + port + "/" + database;
            }
        }

        static Target target(Environment env) {
            String url = env.getProperty("bench.db.url", "");
            if (!url.isEmpty()) {
                var m = JDBC_URL.matcher(url);
                if (!m.matches()) {
                    throw new IllegalStateException("bench.db.url 을 해석할 수 없어 거부합니다");
                }
                return new Target(m.group(1), m.group(2) == null ? 5432 : Integer.parseInt(m.group(2)), m.group(3));
            }
            return new Target(
                    env.getProperty("POSTGRES_HOST", "localhost"),
                    Integer.parseInt(env.getProperty("POSTGRES_PORT", "5432")),
                    env.getProperty("POSTGRES_DB", "sona"));
        }

        static Target requireLocal(Environment env) {
            Target target = target(env);
            if (!LOCAL_HOSTS.contains(target.host()) || target.port() != LOCAL_PORT) {
                throw new IllegalStateException("로컬 docker DB(localhost:" + LOCAL_PORT + ")가 아니어서 거부합니다: " + target
                        + " (localhost:15432·15433 은 운영·개발 RDS 로 가는 SSM 터널)");
            }
            return target;
        }

        static org.springframework.jdbc.datasource.DriverManagerDataSource dataSource(Environment env) {
            Target target = requireLocal(env);
            return new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    target.url(), env.getProperty("POSTGRES_USER", "sona"), env.getProperty("POSTGRES_PASSWORD", ""));
        }
    }

    /**
     * 최종 문항을 로컬 DB 에 검수 1개로 넣는다 (81명 실험용). 지금 있는 칸만 쓴다: 검수(PERSONA_SELECT), 상품설명서 문서, 고른 글을 clauses 로(쪽 번호),
     * questions(APPROVED, reference_answer 비움), question_options, question_evidences. type·심사 점수·찍기율은 final-1.json 에만.
     */
    static final class LocalDbImport {
        private LocalDbImport() {}

        @SuppressWarnings("unchecked")
        static long run(Environment env, String name, Map<String, Object> finalJson, PrintStream out) {
            // 로컬 docker DB(localhost:5432)가 아니면 여기서 거부
            return run(LocalDb.dataSource(env), name, finalJson, out);
        }

        /** 검사는 위 run(env) 가 한다. 이 메서드는 테스트 DB 통합 테스트에서만 직접 부른다 */
        static long run(javax.sql.DataSource dataSource, String name, Map<String, Object> finalJson, PrintStream out) {
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
            var jdbc = new JdbcTemplate(dataSource);
            return tx.execute(status -> {
                Long memberId = jdbc.query(
                        "SELECT id FROM members ORDER BY id LIMIT 1", rs -> rs.next() ? rs.getLong(1) : null);
                if (memberId == null) {
                    throw new IllegalStateException("로컬 DB 에 회원이 없습니다 (앱을 local 프로필로 한 번 실행해 테스트 계정을 만드세요)");
                }
                long reviewId = jdbc.queryForObject(
                        "INSERT INTO reviews (member_id, title, status, current_step) VALUES (?, ?, 'IN_PROGRESS', 'PERSONA_SELECT') RETURNING id",
                        Long.class,
                        memberId,
                        "section bench " + name);
                long documentId = jdbc.queryForObject(
                        "INSERT INTO documents (review_id, document_type, version, original_filename, s3_path) VALUES (?, 'PRODUCT_GUIDE', 1, ?, ?) RETURNING id",
                        Long.class,
                        reviewId,
                        "summary.pdf",
                        "local-bench/" + name + "/summary.pdf");
                int sequence = 0;
                for (var clause : (List<Map<String, Object>>) finalJson.get("readingText")) {
                    jdbc.update(
                            "INSERT INTO clauses (document_id, clause_number, title, content, start_page, end_page, sequence) VALUES (?, NULL, NULL, ?, ?, ?, ?)",
                            documentId,
                            clause.get("content"),
                            clause.get("start_page"),
                            clause.get("end_page"),
                            ++sequence);
                }
                for (var q : (List<Map<String, Object>>) finalJson.get("questions")) {
                    long questionId = jdbc.queryForObject(
                            "INSERT INTO questions (review_id, source_type, question_text, generation_reason, key_phrases, status, approved_at) VALUES (?, 'CASE_BASED', ?, ?, ?, 'APPROVED', now()) RETURNING id",
                            Long.class,
                            reviewId,
                            q.get("question_text"),
                            q.get("generation_reason"),
                            q.get("key_phrases"));
                    for (var o : (List<Map<String, Object>>) q.get("options")) {
                        jdbc.update(
                                "INSERT INTO question_options (question_id, option_key, option_text, is_correct, is_critical) VALUES (?, ?, ?, ?, ?)",
                                questionId,
                                o.get("option_key"),
                                o.get("option_text"),
                                o.get("is_correct"),
                                o.get("is_critical"));
                    }
                    for (var e : (List<Map<String, Object>>) q.get("evidences")) {
                        if (e.containsKey("case_key")) {
                            String key = (String) e.get("case_key");
                            var chunk = jdbc.query(
                                    "SELECT c.id, d.title FROM case_chunk c JOIN dispute_case d ON d.id = c.dispute_case_id"
                                            + " WHERE d.doc_kind = ? AND d.source_key = ? ORDER BY c.chunk_index LIMIT 1",
                                    (rs, i) -> Map.of("id", rs.getLong(1), "title", rs.getString(2)),
                                    switch (key.charAt(0)) {
                                        case 'C' -> "CASE";
                                        case 'S' -> "STANDARD";
                                        default -> "DECISION";
                                    },
                                    key.substring(1));
                            if (!chunk.isEmpty()) {
                                jdbc.update(
                                        "INSERT INTO question_evidences (question_id, case_chunk_id, evidence_text) VALUES (?, ?, ?)",
                                        questionId,
                                        chunk.getFirst().get("id"),
                                        "[분쟁 사례 " + key + "] "
                                                + chunk.getFirst().get("title"));
                            }
                        } else {
                            jdbc.update(
                                    "INSERT INTO question_evidences (question_id, source_page, evidence_text) VALUES (?, ?, ?)",
                                    questionId,
                                    e.get("source_page"),
                                    e.get("evidence_text"));
                        }
                    }
                }
                out.println("로컬 DB: 검수 " + reviewId + ", 조항 " + sequence + "개, 문항 "
                        + ((List<?>) finalJson.get("questions")).size() + "개");
                return reviewId;
            });
        }
    }
}
