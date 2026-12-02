package com.sona.api.document.application.analysis;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sona.api.dispute.search.BenchDisputeSearch;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.openai.OpenAiResponsesClient;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.member.domain.Member;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionEvidence;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * 문서 분석 속도 측정 도구 (이슈 #81). 운영 코드 경로가 아니라 test 소스셋에 있고 {@code ./gradlew analysisBench} 로만 실행한다.
 *
 * <p>pdf 방식: 운영과 같은 {@link ReviewQuestionAnalysisService} 로 같은 파이프라인(상품분석 → 판례검색 → 질문생성 → 근거검증)을 N 번
 * 돌린다. section 방식은 {@link SectionBench}·{@link ReviewBench}. pdf 와 section 의 비교 측정은 로컬 앱으로 한다 (이슈 #107). DB 의 서비스 테이블·S3 대신 메모리 가짜·로컬 파일을 쓰고, 판례 검색만 로컬 docker DB(지식 데이터 복원)에 붙는다.
 * 단계별 시간·토큰·검증 탈락 수는 서비스가 남기는 로그("Review analysis timing", "Question draft outcome")에서 읽는다.
 *
 * <p>설정 우선순위: -D 시스템 속성 → OS 환경변수 → 레포 루트 .env → application.yml. OpenAI 키·문서 본문은 출력하지 않는다.
 */
public final class AnalysisBench {

    static final List<String> STAGES = List.of(
            "PRODUCT_ANALYSIS",
            "DISPUTE_SEARCH",
            "DOCUMENT_READ",
            "SECTION_SCOPE",
            "QUESTION_INPUT",
            "QUESTION_GENERATION",
            "QUESTION_REVIEW",
            "QUESTION_REWRITE",
            "EVIDENCE_VALIDATION",
            "REASON_REWRITE",
            "QUESTION_SAVE");
    private static final String SECTION_LOG = "Review section analysis";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter KST_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    static final List<String> COLUMNS = buildColumns();
    /** 요약 표에 중앙값·최소·최대를 낼 숫자 열 (방식·시각·성공 여부·문항 유형 제외) */
    static final List<String> NUMERIC_COLUMNS = COLUMNS.stream()
            .filter(c -> c.endsWith("_ms")
                    || c.endsWith("_calls")
                    || c.endsWith("_tokens")
                    || List.of("candidates", "rewritten", "verified_questions", "evidence_rejected")
                            .contains(c))
            .toList();

    private static final String TIMING_LOG = "Review analysis timing";
    private static final String OUTCOME_LOG = "Question draft outcome";

    private AnalysisBench() {}

    public static void main(String[] args) throws Exception {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException usage) {
            System.err.println(usage.getMessage());
            System.err.println(Options.USAGE);
            System.exit(2);
            return;
        }
        Path out = run(options, System.in, System.out);
        System.exit(out == null ? 1 : 0);
    }

    /** 실행 결과 폴더를 돌려준다. 확인 단계에서 y 가 아니면 아무것도 하지 않고 null */
    static Path run(Options options, InputStream in, PrintStream out) throws IOException {
        quietLogs();
        var env = environment(options);
        String pipeline = env.getProperty(ReviewQuestionAnalysisConfiguration.PIPELINE_PROPERTY, "pdf")
                .strip();
        boolean section = pipeline.equals(AnalysisStageMetrics.PIPELINE_SECTION);
        if (section && !options.appFlow()) {
            SectionBench.Services services;
            if (options.mock()) {
                services = SectionBench.mockServices();
            } else {
                String model = env.getProperty("sona.question.analysis.model", "");
                if (model.isBlank()) {
                    model = env.getProperty("sona.question.validation.model", "");
                }
                if (model.isBlank() || env.getProperty("OPENAI_API_KEY", "").isBlank()) {
                    out.println("분석 모델(SONA_QUESTION_VALIDATION_MODEL) 또는 OPENAI_API_KEY 가 비어 있습니다. .env 를 확인하세요.");
                    return null;
                }
                services = new SectionBench.Services(
                        new com.sona.api.global.openai.OpenAiResponsesClient(
                                Jackson2ObjectMapperBuilder.json().build(), env),
                        BenchDisputeSearch.create(env),
                        model,
                        false,
                        env.getProperty("sona.question.section.issue-reasoning-effort", ""),
                        env.getProperty("sona.question.section.generation-reasoning-effort", ""),
                        SectionBench.commonNumbers(env.getProperty("sona.question.section.common-numbers", "90일")));
            }
            if (options.generationFrom() != null) {
                if (options.selectionFrom() == null) {
                    out.println("--generation-from 은 --selection-from(같은 고르기)과 함께 써야 합니다.");
                    return null;
                }
                return ReviewBench.run(
                        options,
                        conditions(options, env),
                        in,
                        out,
                        SectionBench::readPdf,
                        services,
                        options.mock() ? ReviewBench.mockPersonas() : ReviewBench.realPersonas(env),
                        env);
            }
            return SectionBench.run(options, conditions(options, env), in, out, SectionBench::readPdf, services);
        }
        if (!section && options.terms() == null) {
            out.println("pdf 방식은 --terms=<약관 PDF> 가 필요합니다.");
            return null;
        }
        var mapper = Jackson2ObjectMapperBuilder.json().build();
        // section 은 약관을 읽지 않는다. 문서 두 개가 있어야 접수되므로 약관 자리에 설명서를 둔다
        var fakes = new Fakes(options.terms() == null ? options.guide() : options.terms(), options.guide());
        DisputeSearchService search = options.mock() ? query -> List.of() : BenchDisputeSearch.create(env);
        String model = env.getProperty("sona.question.analysis.model", "");
        if (model.isBlank()) {
            model = env.getProperty("sona.question.validation.model", "");
        }
        if (!options.mock()
                && (model.isBlank() || env.getProperty("OPENAI_API_KEY", "").isBlank())) {
            out.println(
                    "분석 모델(sona.question.analysis.model / SONA_QUESTION_VALIDATION_MODEL) 또는 OPENAI_API_KEY 가 비어 있습니다. .env 를 확인하세요.");
            return null;
        }
        String analysisModel = options.mock() ? "mock" : model;
        // 회차마다 호출 수·토큰을 세려고 모든 요청에 같은 usage 를 싣는다 (운영 서비스는 usage 를 싣지 않음)
        var usage = new ResponsesUsage[] {new ResponsesUsage()};
        ResponsesClient real = options.mock()
                ? (section ? SectionBench.mockServices().client() : mockClient())
                : new OpenAiResponsesClient(mapper, env);
        if (section && options.mock()) {
            search = SectionBench.mockServices().search();
        }
        ResponsesClient client = request -> real.respond(request.withUsage(usage[0]));
        var timeout = seconds(env, "sona.question.analysis.request-timeout-seconds");
        var totalTimeout = seconds(env, "sona.question.analysis.total-timeout-seconds");
        // 분석 접수(lease)는 DB 표라 bench 에서는 늘 성공하는 가짜. 같은 스레드에서 바로 분석한다 (analyze)
        // section: 앱과 같은 SectionQuestionPipeline. 찍기 검사는 로컬 DB 고정 패널(81명)과 페르소나 GPT
        ReviewBench.Personas personas = null;
        SectionQuestionPipeline sectionPipeline = null;
        if (section) {
            personas = options.mock() ? ReviewBench.mockPersonas() : ReviewBench.realPersonas(env);
            var panel = personas;
            sectionPipeline = new SectionQuestionPipeline(
                    client,
                    search,
                    panel.ai(),
                    panel::cards,
                    mapper,
                    new SectionQuestionPipeline.Settings(
                            analysisModel,
                            env.getProperty("sona.question.section.issue-reasoning-effort", ""),
                            env.getProperty("sona.question.section.generation-reasoning-effort", ""),
                            env.getProperty("sona.question.section.review-reasoning-effort", ""),
                            SectionQuestionPipeline.Settings.commonNumbers(
                                    env.getProperty("sona.question.section.common-numbers", "90일")),
                            env.getProperty("sona.question.section.rewrite.enabled", Boolean.class, false)));
        }
        var lease = mock(ReviewAnalysisLease.class);
        when(lease.finish(anyLong(), any(), anyBoolean())).thenReturn(true);
        var analysis = new ReviewQuestionAnalysisService(
                fakes.reviews,
                fakes.documents,
                new ReviewProductAnalyzer(
                        fakes.storage,
                        client,
                        mapper,
                        new ReviewProductAnalyzer.Settings(analysisModel, timeout, totalTimeout)),
                fakes.storage,
                client,
                search,
                fakes.questions,
                fakes.evidences,
                fakes.options,
                new NoTransactions(),
                mapper,
                analysisModel,
                timeout,
                totalTimeout,
                Runnable::run,
                lease,
                null,
                sectionPipeline,
                null);
        var conditions = conditions(options, env);
        conditions.forEach((k, v) -> out.println("  " + k + ": " + v));
        out.println(section ? sectionPlan(options, env) : plan(options));
        out.print("계속할까요? (y/N) ");
        out.flush();
        String answer = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).readLine();
        if (answer == null || !answer.trim().equalsIgnoreCase("y")) {
            out.println("취소했습니다. 호출하지 않았습니다.");
            return null;
        }

        Path dir = options.out().resolve(options.name());
        Files.createDirectories(dir);
        var logs = capture();
        var rows = new ArrayList<Map<String, String>>();
        for (int run = 1; run <= options.runs(); run++) {
            logs.list.clear();
            fakes.reset();
            usage[0] = new ResponsesUsage();
            long personaCalls = personas == null ? 0 : ReviewBench.calls(personas.registry());
            long personaInput = personas == null ? 0 : ReviewBench.tokens(personas.registry(), "input");
            long personaOutput = personas == null ? 0 : ReviewBench.tokens(personas.registry(), "output");
            var row = new LinkedHashMap<String, String>();
            COLUMNS.forEach(column -> row.put(column, ""));
            row.put("run", String.valueOf(run));
            row.put("pipeline", pipeline);
            row.put("started_at_kst", LocalDateTime.now(KST).format(KST_TIME));
            ReviewQuestionAnalysisService.Result result = null;
            try {
                result = analysis.analyze(1L, 1L);
                row.put("success", "true");
            } catch (BusinessException failure) {
                row.put("success", "false");
                Object reason = failure.getDetails() == null
                        ? null
                        : failure.getDetails().get("reason");
                row.put("error_reason", reason == null ? failure.getErrorCode().name() : reason.toString());
            } catch (RuntimeException failure) {
                row.put("success", "false");
                row.put("error_reason", failure.getClass().getSimpleName());
            }
            row.put("finished_at_kst", LocalDateTime.now(KST).format(KST_TIME));
            readLogs(logs.list, row);
            Files.write(
                    dir.resolve("log-" + run + ".txt"),
                    logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList(),
                    StandardCharsets.UTF_8);
            if (personas != null) {
                row.put("persona_calls", String.valueOf(ReviewBench.calls(personas.registry()) - personaCalls));
                row.put(
                        "persona_input_tokens",
                        String.valueOf(ReviewBench.tokens(personas.registry(), "input") - personaInput));
                row.put(
                        "persona_output_tokens",
                        String.valueOf(ReviewBench.tokens(personas.registry(), "output") - personaOutput));
            }
            var snapshot = usage[0].snapshot();
            row.put("gpt_calls", String.valueOf(snapshot.calls()));
            row.put("input_tokens", String.valueOf(snapshot.input()));
            row.put("output_tokens", String.valueOf(snapshot.output()));
            row.put("reasoning_tokens", String.valueOf(snapshot.reasoning()));
            if (result != null) {
                row.put("verified_questions", String.valueOf(result.questions().size()));
                if (!section) {
                    row.put(
                            "final_types",
                            result.questions().stream()
                                    .collect(Collectors.groupingBy(
                                            q -> q.sourceType().name(), TreeMap::new, Collectors.counting()))
                                    .entrySet()
                                    .stream()
                                    .map(e -> e.getKey() + ":" + e.getValue())
                                    .collect(Collectors.joining(" ")));
                }
                mapper.writerWithDefaultPrettyPrinter()
                        .writeValue(dir.resolve("questions-" + run + ".json").toFile(), questions(result, fakes));
            }
            rows.add(row);
            out.printf(
                    "[%d/%d] success=%s totalMs=%s gptCalls=%s verified=%s rejected=%s %s%n",
                    run,
                    options.runs(),
                    row.get("success"),
                    row.get("total_ms"),
                    row.get("gpt_calls"),
                    row.get("verified_questions"),
                    row.get("evidence_rejected"),
                    row.get("error_reason"));
        }
        writeCsv(dir.resolve("runs.csv"), rows);
        Files.writeString(dir.resolve("summary.md"), summary(options, conditions, rows), StandardCharsets.UTF_8);
        out.println("결과: " + dir.toAbsolutePath());
        return dir;
    }

    // ---------------------------------------------------------------- 입력

    record Options(
            Path terms,
            Path guide,
            int runs,
            String name,
            boolean mock,
            Path out,
            Path envFile,
            Path selectionFrom,
            Path generationFrom,
            boolean importToLocalDb,
            boolean appFlow) {
        static final String USAGE = """
                사용: ./gradlew analysisBench --args="--terms=<약관 PDF> --guide=<설명서 PDF> --name=<실험 이름> [--runs=3]"
                      section 방식(-Dsona.question.pipeline=section): --guide=<상품요약서 PDF> 만 (약관 불필요)
                      --selection-from=<이전 결과의 selection-N.json>: 2단계(특약 쟁점 판정)를 다시 돌리지 않고 그 고르기로 3-2 질문 생성만
                      --generation-from=<3-2 결과의 generation-N.json> (+ --selection-from): 생성은 다시 돌리지 않고 3-3 검사·심사·찍기·최종 고르기만
                      --import-to-local-db: 3-3 최종 문항을 로컬 DB(localhost)에만 검수 1개로 넣는다 (81명 실험용)
                      --flow=app: section 도 앱과 같은 분석 서비스(runAnalysis)로 끝까지 (pdf 와 비교 측정용, 이슈 #107)
                      설정 덮어쓰기: -Dsona.question.analysis.compact-generation-input=true 처럼 -D 로 (gradlew 앞이 아니라 뒤에)
                      --mock: 키·DB 없이 고정 가짜 응답으로 도구만 점검 (문서 경로를 안 주면 테스트용 PDF 를 만든다)
                      --out=bench-results (기본), --env=.env (기본, 레포 루트 기준)""";

        static Options parse(String[] args) throws IOException {
            Map<String, String> values = new LinkedHashMap<>();
            boolean mock = false;
            boolean importToLocalDb = false;
            for (String arg : args) {
                if (arg.equals("--mock")) {
                    mock = true;
                } else if (arg.equals("--import-to-local-db")) {
                    importToLocalDb = true;
                } else if (arg.startsWith("--") && arg.contains("=")) {
                    values.put(arg.substring(2, arg.indexOf('=')), arg.substring(arg.indexOf('=') + 1));
                } else {
                    throw new IllegalArgumentException("알 수 없는 인자: " + arg);
                }
            }
            String name = values.get("name");
            if (name == null || !name.matches("[A-Za-z0-9._-]{1,60}")) {
                throw new IllegalArgumentException("--name 은 영문·숫자·. _ - 로 60자 이하 (결과 폴더 이름)");
            }
            int runs = Integer.parseInt(values.getOrDefault("runs", "3"));
            if (runs < 1 || runs > 20) {
                throw new IllegalArgumentException("--runs 는 1~20");
            }
            Path terms = values.containsKey("terms") ? Path.of(values.get("terms")) : null;
            Path guide = values.containsKey("guide") ? Path.of(values.get("guide")) : null;
            if (mock && (terms == null || guide == null)) {
                var fixtures = MockFixtures.write(Files.createTempDirectory("analysis-bench-mock"));
                terms = terms == null ? fixtures[0] : terms;
                guide = guide == null ? fixtures[1] : guide;
            }
            // --terms 는 pdf 방식에서만 필요하다 (section 방식은 상품요약서만 읽는다). 방식은 설정을 읽은 뒤 run 에서 확인
            if (guide == null || !Files.isRegularFile(guide)) {
                throw new IllegalArgumentException("--guide PDF 파일이 없습니다: " + guide);
            }
            if (terms != null && !Files.isRegularFile(terms)) {
                throw new IllegalArgumentException("--terms PDF 파일이 없습니다: " + terms);
            }
            return new Options(
                    terms,
                    guide,
                    runs,
                    name,
                    mock,
                    Path.of(values.getOrDefault("out", "bench-results")),
                    Path.of(values.getOrDefault("env", ".env")),
                    values.containsKey("selection-from") ? Path.of(values.get("selection-from")) : null,
                    values.containsKey("generation-from") ? Path.of(values.get("generation-from")) : null,
                    importToLocalDb,
                    "app".equals(values.get("flow")));
        }
    }

    static StandardEnvironment environment(Options options) throws IOException {
        var env = new StandardEnvironment(); // -D 시스템 속성, OS 환경변수가 먼저
        var sources = env.getPropertySources();
        if (options.mock()) {
            sources.addFirst(new MapPropertySource(
                    "bench-mock", Map.of("OPENAI_API_KEY", "mock-not-used", "sona.question.analysis.model", "mock")));
        }
        if (Files.isRegularFile(options.envFile())) {
            sources.addLast(new PropertiesPropertySource("dotenv", dotEnv(options.envFile())));
        }
        for (var source :
                new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))) {
            sources.addLast(source);
        }
        return env;
    }

    private static Properties dotEnv(Path file) throws IOException {
        var properties = new Properties();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            int eq = trimmed.indexOf('=');
            if (trimmed.isEmpty() || trimmed.startsWith("#") || eq <= 0) {
                continue;
            }
            properties.setProperty(
                    trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
        }
        return properties;
    }

    /** 실행 조건 (키 값은 적지 않는다) */
    static Map<String, String> conditions(Options options, StandardEnvironment env) {
        var c = new LinkedHashMap<String, String>();
        c.put("실험 이름", options.name());
        c.put("모드", options.mock() ? "mock (실제 호출 없음)" : "실제 OpenAI 호출");
        String model = env.getProperty("sona.question.analysis.model", "");
        c.put("분석 모델", model.isBlank() ? env.getProperty("sona.question.validation.model", "") : model);
        c.put("방식", env.getProperty(ReviewQuestionAnalysisConfiguration.PIPELINE_PROPERTY, "pdf"));
        c.put(
                "약관",
                options.terms() == null ? "(없음)" : options.terms().getFileName().toString());
        c.put("설명서", options.guide().getFileName().toString());
        c.put("반복", String.valueOf(options.runs()));
        c.put("판례 검색 DB", options.mock() ? "(mock: 검색 결과 없음)" : BenchDisputeSearch.describe(env));
        var overrides = new TreeMap<String, String>();
        System.getProperties().forEach((k, v) -> {
            if (k.toString().startsWith("sona.")) {
                overrides.put(k.toString(), v.toString());
            }
        });
        c.put("덮어쓴 설정(-D)", overrides.isEmpty() ? "없음" : overrides.toString());
        c.put(
                "OPENAI_API_KEY",
                options.mock()
                        ? "사용 안 함 (mock)"
                        : env.getProperty("OPENAI_API_KEY", "").isBlank() ? "없음" : "있음 (값은 출력 안 함)");
        return c;
    }

    static String plan(Options options) {
        int n = options.runs();
        if (options.mock()) {
            return "예상 호출: 없음 (mock). 반복 %d회".formatted(n);
        }
        return """
                예상 호출 (반복 %d회):
                  GPT(Responses) 회당 2회 (상품분석 1 + 질문생성 1) → %d회, 상품분석 재시도가 생기면 회당 +1 (최대 %d회)
                  임베딩(판례 검색어) 회당 최대 5회 (+재시도 1) → 최대 %d회""".formatted(n, 2 * n, 3 * n, 6 * n);
    }

    /** section 앱 흐름(--flow=app) 예상 호출. v2 실측(2026-12-02, summary.pdf) 기준 근사 */
    static String sectionPlan(Options options, StandardEnvironment env) {
        int n = options.runs();
        if (options.mock()) {
            return "예상 호출: 없음 (mock). 반복 %d회".formatted(n);
        }
        boolean rewrite = env.getProperty("sona.question.section.rewrite.enabled", Boolean.class, false);
        return """
                section 예상 호출 (반복 %d회, 회당):
                  GPT(Responses) 쟁점 판정 = 특약 후보 수(summary.pdf 28) + 구간 생성(약 32~40) + 품질 심사(약 20)%s
                  페르소나 GPT 찍기 검사 10회%s
                  임베딩(판례 검색) 약 150~160회""".formatted(
                        n, rewrite ? " + 다시 쓰기 최대 8 + 재심사 최대 8" : "", rewrite ? " + 찍기 재검사 10회(다시 쓴 문항이 있을 때)" : "");
    }

    // ---------------------------------------------------------------- 결과

    private static List<String> buildColumns() {
        var c = new ArrayList<>(List.of(
                "run",
                "pipeline",
                "started_at_kst",
                "finished_at_kst",
                "success",
                "error_reason",
                "failed_stage",
                "total_ms"));
        STAGES.forEach(stage -> c.add(stage.toLowerCase() + "_ms"));
        c.addAll(List.of(
                "gpt_calls",
                "input_tokens",
                "output_tokens",
                "reasoning_tokens",
                "persona_calls",
                "persona_input_tokens",
                "persona_output_tokens",
                "candidates",
                "rewritten",
                "verified_questions",
                "final_types",
                "evidence_rejected"));
        return List.copyOf(c);
    }

    @SuppressWarnings("unchecked")
    static void readLogs(List<ILoggingEvent> events, Map<String, String> row) {
        for (ILoggingEvent event : events) {
            Object[] args = event.getArgumentArray();
            // "Review analysis timing: reviewId, pipeline, saved, totalMs, stagesMs"
            if (event.getMessage().startsWith(TIMING_LOG) && args != null && args.length >= 5) {
                row.put("total_ms", String.valueOf(args[3]));
                var stages = (Map<String, Long>) args[4];
                STAGES.forEach(stage -> row.put(stage.toLowerCase() + "_ms", str(stages.get(stage))));
                if (!Boolean.TRUE.equals(args[2])) {
                    stages.keySet().stream()
                            .filter(stage -> !stage.equals("RECOVERY"))
                            .reduce((first, second) -> second)
                            .ifPresent(stage -> row.put("failed_stage", stage));
                }
            } else if (event.getMessage().startsWith(SECTION_LOG) && args != null && args.length >= 8) {
                // "reviewId, generated, afterJudge, afterGuess, rewritten, final, drafts, types, usage"
                row.put("candidates", String.valueOf(args[1]));
                row.put("rewritten", String.valueOf(args[4]));
                row.put(
                        "final_types",
                        ((Map<?, ?>) args[7])
                                .entrySet().stream()
                                        .map(e -> e.getKey() + ":" + e.getValue())
                                        .collect(Collectors.joining(" ")));
            } else if (event.getMessage().startsWith(OUTCOME_LOG) && args != null && args.length >= 4) {
                // 후보 수는 유형별 맵({CASE_BASED=.., MISUNDERSTANDING=..})으로 남는다
                row.put(
                        "candidates",
                        String.valueOf(
                                args[0] instanceof Map<?, ?> byType
                                        ? byType.values().stream()
                                                .mapToInt(v -> ((Number) v).intValue())
                                                .sum()
                                        : args[0]));
                var byType = (Map<String, Map<String, Integer>>) args[3];
                int rejected = byType.values().stream()
                        .flatMap(m -> m.values().stream())
                        .mapToInt(Integer::intValue)
                        .sum();
                row.put("evidence_rejected", String.valueOf(rejected));
            }
        }
    }

    private static Map<String, Object> questions(ReviewQuestionAnalysisService.Result result, Fakes fakes) {
        var out = new LinkedHashMap<String, Object>();
        out.put("productAnalysis", result.productAnalysis());
        var list = new ArrayList<Map<String, Object>>();
        for (var created : result.questions()) {
            var q = new LinkedHashMap<String, Object>();
            q.put("sourceType", created.sourceType());
            q.put("questionText", created.questionText());
            fakes.savedQuestions.stream()
                    .filter(saved -> saved.getId().equals(created.questionId()))
                    .findFirst()
                    .ifPresent(saved -> q.put("generationReason", saved.getGenerationReason()));
            q.put("options", created.options());
            q.put(
                    "evidences",
                    fakes.savedEvidences.stream()
                            .filter(e -> e.getQuestion().getId().equals(created.questionId()))
                            .map(e -> {
                                var m = new LinkedHashMap<String, Object>();
                                m.put("sourcePage", e.getSourcePage());
                                m.put("caseChunkId", e.getCaseChunkId());
                                m.put("text", e.getEvidenceText());
                                return m;
                            })
                            .toList());
            list.add(q);
        }
        out.put("questions", list);
        return out;
    }

    static void writeCsv(Path file, List<Map<String, String>> rows) throws IOException {
        writeCsv(file, COLUMNS, rows);
    }

    static void writeCsv(Path file, List<String> columns, List<Map<String, String>> rows) throws IOException {
        var lines = new ArrayList<String>();
        lines.add(String.join(",", columns));
        for (var row : rows) {
            lines.add(columns.stream().map(c -> csv(row.get(c))).collect(Collectors.joining(",")));
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        return value.contains(",") || value.contains("\"") ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
    }

    static String summary(Options options, Map<String, String> conditions, List<Map<String, String>> rows) {
        var ok = rows.stream().filter(r -> "true".equals(r.get("success"))).toList();
        var sb = new StringBuilder("# 분석 속도 실험: ")
                .append(options.name())
                .append("\n\n")
                .append("- 실행: ")
                .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
                .append('\n');
        conditions.forEach(
                (k, v) -> sb.append("- ").append(k).append(": ").append(v).append('\n'));
        sb.append("- 성공: ").append(ok.size()).append(" / ").append(rows.size()).append("\n\n");
        sb.append(statsTable(rows, NUMERIC_COLUMNS));
        var failed = rows.stream().filter(r -> !"true".equals(r.get("success"))).toList();
        if (!failed.isEmpty()) {
            sb.append("\n실패 회차\n\n");
            failed.forEach(r -> sb.append("- ")
                    .append(r.get("run"))
                    .append("회차: ")
                    .append(r.get("error_reason"))
                    .append(" (단계 ")
                    .append(r.get("failed_stage"))
                    .append(")\n"));
        }
        return sb.toString();
    }

    /** 성공한 회차 기준 중앙값·최소·최대 표 */
    static String statsTable(List<Map<String, String>> rows, List<String> columns) {
        var ok = rows.stream().filter(r -> "true".equals(r.get("success"))).toList();
        var sb = new StringBuilder("성공한 회차 기준 (실패 회차는 아래 목록)\n\n| 항목 | 중앙값 | 최소 | 최대 |\n|---|---|---|---|\n");
        for (String column : columns) {
            var values = ok.stream()
                    .map(r -> r.get(column))
                    .filter(v -> v != null && !v.isBlank())
                    .map(Double::parseDouble)
                    .sorted()
                    .toList();
            if (values.isEmpty()) {
                sb.append("| ").append(column).append(" | - | - | - |\n");
                continue;
            }
            int n = values.size();
            double median = n % 2 == 1 ? values.get(n / 2) : (values.get(n / 2 - 1) + values.get(n / 2)) / 2;
            sb.append("| ")
                    .append(column)
                    .append(" | ")
                    .append(num(median))
                    .append(" | ")
                    .append(num(values.getFirst()))
                    .append(" | ")
                    .append(num(values.getLast()))
                    .append(" |\n");
        }
        return sb.toString();
    }

    private static String num(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.format("%.1f", v);
    }

    private static String str(Object v) {
        return v == null ? "" : v.toString();
    }

    // ---------------------------------------------------------------- 가짜 부품

    /** DB 서비스 테이블·S3 대신. 검수 1건·문서 2개(로컬 파일), 저장되는 질문·근거는 메모리에 모은다 */
    static final class Fakes {
        final ReviewRepository reviews = mock(ReviewRepository.class);
        final DocumentRepository documents = mock(DocumentRepository.class);
        final QuestionRepository questions = mock(QuestionRepository.class);
        final QuestionEvidenceRepository evidences = mock(QuestionEvidenceRepository.class);
        final QuestionOptionRepository options = mock(QuestionOptionRepository.class);
        final DocumentStorage storage;
        final List<Question> savedQuestions = new ArrayList<>();
        final List<QuestionEvidence> savedEvidences = new ArrayList<>();
        private final AtomicLong ids = new AtomicLong();
        private final Member member = Member.builder()
                .employeeNumber("00000000")
                .name("bench")
                .passwordHash("-")
                .build();

        Fakes(Path terms, Path guide) {
            // 가짜 문서를 먼저 만든다 (다른 가짜의 응답을 정하는 도중에 만들면 Mockito 가 거절)
            Document termsDocument = document(terms);
            Document guideDocument = document(guide);
            when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(anyLong(), eq(DocumentType.TERMS)))
                    .thenReturn(Optional.of(termsDocument));
            when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(
                            anyLong(), eq(DocumentType.PRODUCT_GUIDE)))
                    .thenReturn(Optional.of(guideDocument));
            when(questions.save(org.mockito.ArgumentMatchers.any(Question.class)))
                    .thenAnswer(invocation -> {
                        Question q = invocation.getArgument(0);
                        ReflectionTestUtils.setField(q, "id", ids.incrementAndGet());
                        savedQuestions.add(q);
                        return q;
                    });
            when(evidences.save(org.mockito.ArgumentMatchers.any(QuestionEvidence.class)))
                    .thenAnswer(invocation -> {
                        savedEvidences.add(invocation.getArgument(0));
                        return invocation.getArgument(0);
                    });
            when(options.save(org.mockito.ArgumentMatchers.any(QuestionOption.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            storage = new LocalFileStorage();
            reset();
        }

        /** 회차마다 새 검수(문서 업로드 단계)로 시작 */
        void reset() {
            savedQuestions.clear();
            savedEvidences.clear();
            var review = Review.builder().member(member).title("bench").build();
            when(reviews.lockOwnedForAnalysis(anyLong(), anyLong())).thenReturn(Optional.of(review));
        }

        private static Document document(Path file) {
            var document = mock(Document.class);
            when(document.getS3Path()).thenReturn(file.toAbsolutePath().toString());
            return document;
        }
    }

    /** 키 = 로컬 파일 경로 */
    static final class LocalFileStorage implements DocumentStorage {
        @Override
        public Optional<InputStream> get(String key) throws StorageException {
            try {
                return Optional.of(Files.newInputStream(Path.of(key)));
            } catch (IOException failure) {
                throw new StorageException(FailureReason.FAILED, failure);
            }
        }

        @Override
        public void put(String key, long contentLength, String uploadMarker, UploadSource source) {
            throw new UnsupportedOperationException("bench 는 읽기만 한다");
        }

        @Override
        public Optional<Metadata> head(String key) {
            throw new UnsupportedOperationException("bench 는 읽기만 한다");
        }

        @Override
        public void delete(String key) {
            throw new UnsupportedOperationException("bench 는 읽기만 한다");
        }
    }

    /** 서비스 테이블이 메모리 가짜라 실제 트랜잭션이 필요 없다 */
    static final class NoTransactions implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {}

        @Override
        public void rollback(TransactionStatus status) {}
    }

    /** --mock: 기존 테스트의 고정 응답. 호출 수·토큰 열이 채워지는지 보려고 회당 가짜 토큰을 더한다 */
    static ResponsesClient mockClient() {
        return request -> {
            if (request.usage() != null) {
                request.usage().addCall();
                request.usage().addTokens(1000, 200, 50);
            }
            return request.schemaName().equals("review_product_analysis")
                    ? new ResponsesClient.Completed(ReviewProductAnalyzerTest.PRODUCT_JSON)
                    : new ResponsesClient.Completed(QuestionDraftOutputTest.wrap(QuestionDraftOutputTest.DRAFT));
        };
    }

    static final class MockFixtures {
        /** 기존 테스트(ReviewAnalysisServiceTest)와 같은 문서: 위 고정 응답의 근거 문장이 들어 있다 */
        static Path[] write(Path dir) throws IOException {
            Path terms = dir.resolve("mock-terms.pdf");
            Path guide = dir.resolve("mock-guide.pdf");
            Files.write(terms, PdfFixture.pdf("Cover", "Article 1 (Payment)\n1. Pay in 30% after proof."));
            Files.write(guide, PdfFixture.pdf("Cover", "Pay after proof."));
            return new Path[] {terms, guide};
        }
    }

    // ---------------------------------------------------------------- 공통

    private static Duration seconds(StandardEnvironment env, String property) {
        Integer seconds = env.getProperty(property, Integer.class);
        return seconds == null ? null : Duration.ofSeconds(seconds);
    }

    private static void quietLogs() {
        var context = (LoggerContext) LoggerFactory.getILoggerFactory();
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).setLevel(Level.WARN);
        context.getLogger("com.sona.api.document.application.analysis").setLevel(Level.INFO);
    }

    private static ListAppender<ILoggingEvent> capture() {
        var context = (LoggerContext) LoggerFactory.getILoggerFactory();
        var appender = new ListAppender<ILoggingEvent>();
        appender.setContext(context);
        appender.start();
        Function<Class<?>, ch.qos.logback.classic.Logger> logger = type -> context.getLogger(type);
        logger.apply(ReviewQuestionAnalysisService.class).addAppender(appender);
        logger.apply(QuestionDraftOutput.class).addAppender(appender);
        logger.apply(SectionQuestionPipeline.class).addAppender(appender);
        logger.apply(SectionDrafts.class).addAppender(appender);
        return appender;
    }
}
