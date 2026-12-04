package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.analysis.SectionAnswerCandidates.Candidate;
import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Request;
import com.sona.api.global.openai.ResponsesClient.Text;
import com.sona.api.global.openai.ResponsesUsage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * section 방식 구간별 질문 생성 (이슈 #84, 3-2).
 *
 * <ol>
 *   <li>고른 글(항상 넣기 + 고른 특약)을 블록마다 구간으로 나누고({@link SectionSegments#splitForGeneration}), 구간마다 정답 후보 사실을
 *       코드로 뽑는다({@link SectionAnswerCandidates}). 후보가 0개인 구간은 검색·GPT 를 하지 않는다
 *   <li>후보가 있는 구간마다 판례 20건 검색(사례·해결기준 14 + 결정례 6)
 *   <li>구간마다 GPT 생성(병렬 최대 {@value #PARALLEL}): 이 구간 글 + 후보 사실 + 판례 20건(각 항목 350자). 고른 글 전체와 다른 구간 질문은
 *       보내지 않는다 (중복 합치기는 3-3)
 *   <li>코드 확인: 정답이 후보 숫자 그대로인지, 3지선다·같은 단위·정답 1개, 근거 문구에 정답 숫자가 있고 구간 글에 실제로 있는지, 근거 사례가 넘겨준
 *       것인지, 구간당 {@value #MAX_QUESTIONS_PER_SEGMENT}개 이하
 * </ol>
 */
final class SectionQuestionGeneration {
    static final int PARALLEL = 6;
    static final int MAX_QUESTIONS_PER_SEGMENT = 3;
    static final String SCHEMA_NAME = "section_question_generation";

    private final ResponsesClient client;
    private final DisputeSearchService search;
    private final ObjectMapper mapper;
    private final String model;
    private final Duration requestTimeout;
    private final String reasoningEffort;
    private final String instructions;

    /**
     * 숫자형만 쓰기(이슈 #131)일 때 프롬프트 끝에 붙인다. 붙이지 않으면 GPT 가 숫자 후보가 있는 구간에서도 조건형·대상형을 만들어, 코드 검사에서 모두
     * 빠지고 분석이 실패했다 (이슈 #133, 검수 43: 생성 3 → 숫자형 0)
     */
    static final String NUMERIC_ONLY_NOTE = """


            ## 이번 요청: 숫자형만

            - 질문 유형은 **NUMERIC(숫자형)만** 만든다. CONDITION·TARGET 은 만들지 않는다.
            - 정답은 후보 목록의 "숫자:" 항목에 있는 숫자로만 만들고, 세 보기 모두 정답과 같은 단위의 숫자로 쓴다.
            - 조건·예외 문장도 그 안의 숫자(기간·비율·금액·횟수)를 묻는 숫자형으로 만들 수 있으면 그렇게 만든다.
            """;

    SectionQuestionGeneration(
            ResponsesClient client,
            DisputeSearchService search,
            ObjectMapper mapper,
            String model,
            Duration requestTimeout,
            String reasoningEffort) {
        this(client, search, mapper, model, requestTimeout, reasoningEffort, false);
    }

    SectionQuestionGeneration(
            ResponsesClient client,
            DisputeSearchService search,
            ObjectMapper mapper,
            String model,
            Duration requestTimeout,
            String reasoningEffort,
            boolean numericOnly) {
        this.client = client;
        this.search = search;
        this.mapper = mapper;
        this.model = model;
        this.requestTimeout = requestTimeout;
        this.reasoningEffort = reasoningEffort;
        String base = AnalysisPrompt.read("section_question_generation_v3.md");
        this.instructions = numericOnly ? base + NUMERIC_ONLY_NOTE : base;
    }

    /** GPT 에 보내는 지시문 (테스트용) */
    String instructions() {
        return instructions;
    }

    /** 문항 유형 (3-2 v2): 숫자형, 조건·예외형(어떤 경우 지급되지 않나·감액되나), 대상형(어떤 특약·대상에 적용되나) */
    enum QuestionType {
        NUMERIC,
        CONDITION,
        TARGET
    }

    /** 조건·예외형·대상형 근거 문구의 최소 길이 (공백 제외) */
    static final int MIN_RULE_QUOTE_CHARS = 8;

    enum OptionKind {
        ANSWER,
        CONSUMER_BELIEF,
        OTHER_TARGET
    }

    record Segment(String blockTitle, String text, List<Candidate> candidates) {
        boolean needsGeneration() {
            return !candidates.isEmpty();
        }
    }

    record Option(String value, OptionKind kind, boolean correct, boolean critical) {}

    record Question(
            QuestionType type,
            String questionText,
            String answer,
            List<Option> options,
            String answerReason,
            String evidenceSentence,
            String evidenceQuote,
            List<String> caseKeys) {}

    record Rejected(String questionText, String reason) {}

    record SegmentResult(
            Segment segment, List<DisputeHit> cases, List<Question> questions, List<Rejected> rejected, String error) {}

    record Plan(List<Segment> segments) {
        List<Segment> toGenerate() {
            return segments.stream().filter(Segment::needsGeneration).toList();
        }

        int candidates() {
            return segments.stream().mapToInt(s -> s.candidates().size()).sum();
        }

        /** 숫자 후보 문장 수 */
        int numericCandidates() {
            return (int) segments.stream()
                    .flatMap(s -> s.candidates().stream())
                    .filter(Candidate::numeric)
                    .count();
        }

        /** 조건·예외 후보 문장 수 */
        int ruleCandidates() {
            return (int) segments.stream()
                    .flatMap(s -> s.candidates().stream())
                    .filter(Candidate::rule)
                    .count();
        }
    }

    record Result(List<SegmentResult> segments, long searchMs, long generationMs, int searchFailures) {
        Result {
            segments = List.copyOf(segments);
        }

        int questions() {
            return segments.stream().mapToInt(s -> s.questions().size()).sum();
        }

        int rejected() {
            return segments.stream().mapToInt(s -> s.rejected().size()).sum();
        }

        long questions(QuestionType type) {
            return segments.stream()
                    .flatMap(s -> s.questions().stream())
                    .filter(q -> q.type() == type)
                    .count();
        }
    }

    /**
     * 고른 블록을 구간으로 나누고 후보 사실을 뽑는다 (GPT·검색 없음). 숫자 반복 수는 그 구간 안에서 센다 (이슈 #128). 글 전체에서 세면 특약마다
     * 반복되는 표 숫자(1년 미만 50% 등) 때문에 대부분 구간이 후보 없음으로 빠졌다. 다른 문항에 정답이 드러나는 것은 합치기·정답 노출 검사가 거른다.
     */
    static Plan plan(List<Block> selected, Set<String> commonNumbers) {
        var segments = new ArrayList<Segment>();
        for (Block block : selected) {
            for (String text : SectionSegments.splitForGeneration(block.text())) {
                segments.add(new Segment(
                        block.title(),
                        text,
                        SectionAnswerCandidates.extract(text, SectionSegments.compact(text), commonNumbers)));
            }
        }
        return new Plan(segments);
    }

    Result generate(Plan plan, ResponsesUsage usage) {
        var failures = new AtomicInteger();
        var targets = plan.toGenerate();
        long t0 = System.nanoTime();
        List<List<DisputeHit>> cases = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(PARALLEL)) {
            var futures = new ArrayList<Future<List<DisputeHit>>>();
            for (var segment : targets) {
                futures.add(pool.submit(() -> {
                    try {
                        return search.search(segment.text());
                    } catch (BusinessException failure) {
                        failures.incrementAndGet();
                        return List.<DisputeHit>of();
                    }
                }));
            }
            futures.forEach(f -> cases.add(get(f)));
        }
        long t1 = System.nanoTime();
        var results = new ArrayList<SegmentResult>();
        try (var pool = Executors.newFixedThreadPool(PARALLEL)) {
            var futures = new ArrayList<Future<SegmentResult>>();
            for (int i = 0; i < targets.size(); i++) {
                int index = i;
                futures.add(pool.submit(() -> generate(targets.get(index), cases.get(index), usage)));
            }
            futures.forEach(f -> results.add(get(f)));
        }
        long t2 = System.nanoTime();
        return new Result(results, (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, failures.get());
    }

    private SegmentResult generate(Segment segment, List<DisputeHit> cases, ResponsesUsage usage) {
        var response = client.respond(new Request(
                model,
                instructions,
                List.of(new Text(input(segment, cases))),
                SCHEMA_NAME,
                schema(),
                requestTimeout,
                usage,
                reasoningEffort));
        var questions = new ArrayList<Question>();
        var rejected = new ArrayList<Rejected>();
        if (!(response instanceof Completed completed)) {
            return new SegmentResult(
                    segment, cases, List.of(), List.of(), response.getClass().getSimpleName());
        }
        String error = verify(completed.json(), segment, cases, questions, rejected);
        return new SegmentResult(segment, cases, List.copyOf(questions), List.copyOf(rejected), error);
    }

    String input(Segment segment, List<DisputeHit> cases) {
        var sb = new StringBuilder("구간 글:\n").append(segment.text()).append("\n\n정답 후보 사실:\n");
        for (var candidate : segment.candidates()) {
            if (candidate.numeric()) {
                sb.append("- 숫자: ")
                        .append(String.join(", ", candidate.numbers()))
                        .append(" | 문장: ")
                        .append(candidate.sentence())
                        .append('\n');
            }
            if (candidate.rule()) {
                sb.append("- 조건·예외: ")
                        .append(String.join(", ", candidate.markers()))
                        .append(" | 문장: ")
                        .append(candidate.sentence())
                        .append('\n');
            }
        }
        sb.append("\n분쟁 사례 목록:\n");
        for (var hit : cases) {
            sb.append("\ncaseKey=").append(hit.caseKey()).append(" | 종류=").append(hit.docKind());
            append(sb, "제목", hit.title());
            append(sb, "소비자 주장", hit.complaint());
            append(sb, "쟁점", hit.disputeIssue());
            append(sb, "판단 이유", hit.decisionReason());
            sb.append('\n');
        }
        return sb.toString();
    }

    private static void append(StringBuilder sb, String label, String value) {
        if (value != null && !value.isBlank()) {
            String text = value.strip();
            if (text.length() > SectionRiderScoring.CASE_FIELD_CHARS) {
                text = text.substring(0, SectionRiderScoring.CASE_FIELD_CHARS);
            }
            sb.append('\n').append(label).append(": ").append(text);
        }
    }

    String verify(
            String json, Segment segment, List<DisputeHit> cases, List<Question> questions, List<Rejected> rejected) {
        Set<String> caseKeys = new HashSet<>();
        cases.forEach(c -> caseKeys.add(c.caseKey()));
        Set<String> candidateNumbers = new LinkedHashSet<>();
        segment.candidates().forEach(c -> candidateNumbers.addAll(c.numbers()));
        String compactSegment = SectionSegments.compact(segment.text());
        JsonNode root;
        try {
            root = new AnalysisJson(mapper).read(json);
        } catch (BusinessException failure) {
            return "INVALID_JSON";
        }
        if (root == null || root.size() != 1 || !root.path("questions").isArray()) {
            return "INVALID_MODEL_RESPONSE";
        }
        boolean hasRuleCandidates = segment.candidates().stream().anyMatch(Candidate::rule);
        boolean malformed = false;
        for (JsonNode item : root.path("questions")) {
            String text = item.path("questionText").asText("");
            if (!hasQuestionShape(item)) {
                malformed = true;
                rejected.add(new Rejected(text, "INVALID_MODEL_RESPONSE"));
                continue;
            }
            String reason = problem(item, candidateNumbers, hasRuleCandidates, compactSegment, caseKeys);
            if (reason == null && questions.size() >= MAX_QUESTIONS_PER_SEGMENT) {
                reason = "OVER_SEGMENT_LIMIT";
            }
            if (reason != null) {
                rejected.add(new Rejected(text, reason));
                continue;
            }
            var options = new ArrayList<Option>();
            for (JsonNode o : item.path("options")) {
                options.add(new Option(
                        o.path("value").asText(),
                        OptionKind.valueOf(o.path("kind").asText()),
                        o.path("correct").asBoolean(),
                        o.path("critical").asBoolean()));
            }
            var keys = new ArrayList<String>();
            item.path("caseKeys").forEach(k -> keys.add(k.asText()));
            var type = QuestionType.valueOf(item.path("type").asText());
            questions.add(new Question(
                    type,
                    text,
                    type == QuestionType.NUMERIC
                            ? SectionSegments.compact(item.path("answer").asText())
                            : item.path("answer").asText().strip(),
                    List.copyOf(options),
                    item.path("answerReason").asText(""),
                    item.path("evidenceSentence").asText(""),
                    item.path("evidenceQuote").asText(""),
                    List.copyOf(keys)));
        }
        return malformed ? "INVALID_MODEL_RESPONSE" : null;
    }

    private static boolean hasQuestionShape(JsonNode item) {
        if (!item.isObject() || item.size() != 8 || !hasEnumValue(item.path("type"), QuestionType.class)) {
            return false;
        }
        for (String field : List.of("questionText", "answer", "answerReason", "evidenceSentence", "evidenceQuote")) {
            if (!item.path(field).isTextual()) {
                return false;
            }
        }
        if (!item.path("options").isArray() || !item.path("caseKeys").isArray()) {
            return false;
        }
        for (var option : item.path("options")) {
            if (!option.isObject()
                    || option.size() != 4
                    || !option.path("value").isTextual()
                    || !hasEnumValue(option.path("kind"), OptionKind.class)
                    || !option.path("correct").isBoolean()
                    || !option.path("critical").isBoolean()) {
                return false;
            }
        }
        for (var key : item.path("caseKeys")) {
            if (!key.isTextual()) {
                return false;
            }
        }
        return true;
    }

    private static <E extends Enum<E>> boolean hasEnumValue(JsonNode node, Class<E> type) {
        if (!node.isTextual()) {
            return false;
        }
        try {
            Enum.valueOf(type, node.textValue());
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /**
     * 문제가 없으면 null, 있으면 버리는 이유. 공통: 3지선다·보기 종류·정답 1개(critical 아님)·근거 문구가 구간 글에 실제로 있음·근거 사례.
     * 숫자형만: 정답이 후보 숫자 그대로, 세 보기 같은 단위, 근거 문구에 정답 숫자. 조건·예외형은 구간에 조건·예외 후보가 있어야 하고, 조건·예외형·대상형
     * 근거 문구는 {@value #MIN_RULE_QUOTE_CHARS}자 이상.
     */
    private static String problem(
            JsonNode item,
            Set<String> candidateNumbers,
            boolean hasRuleCandidates,
            String compactSegment,
            Set<String> caseKeys) {
        if (item.path("questionText").asText("").isBlank()) {
            return "EMPTY_QUESTION";
        }
        var type = QuestionType.valueOf(item.path("type").textValue());
        boolean numeric = type == QuestionType.NUMERIC;
        String answer = SectionSegments.compact(item.path("answer").asText(""));
        if (answer.isEmpty()) {
            return "EMPTY_ANSWER";
        }
        if (numeric && !candidateNumbers.contains(answer)) {
            return "ANSWER_NOT_CANDIDATE";
        }
        if (type == QuestionType.CONDITION && !hasRuleCandidates) {
            return "NO_RULE_CANDIDATE";
        }
        var options = item.path("options");
        if (options.size() != 3) {
            return "NOT_THREE_OPTIONS";
        }
        String unit = SectionAnswerCandidates.unit(answer);
        Set<String> kinds = new HashSet<>();
        Set<String> values = new HashSet<>();
        int correct = 0;
        for (JsonNode o : options) {
            String value = SectionSegments.compact(o.path("value").asText(""));
            String kind = o.path("kind").asText("");
            boolean isCorrect = o.path("correct").asBoolean();
            if (value.isEmpty()) {
                return "EMPTY_OPTION";
            }
            if (numeric
                    && (!value.matches("[\\d,.]+.*")
                            || !SectionAnswerCandidates.unit(value).equals(unit))) {
                return "UNIT_MISMATCH";
            }
            if (!values.add(value)) {
                return "DUPLICATE_OPTION";
            }
            kinds.add(kind);
            if (isCorrect) {
                correct++;
                if (!value.equals(answer) || !kind.equals(OptionKind.ANSWER.name())) {
                    return "CORRECT_OPTION_NOT_ANSWER";
                }
                if (o.path("critical").asBoolean()) {
                    return "CORRECT_OPTION_CRITICAL";
                }
            }
        }
        if (correct != 1) {
            return "NOT_ONE_CORRECT";
        }
        if (!kinds.equals(Set.of("ANSWER", "CONSUMER_BELIEF", "OTHER_TARGET"))) {
            return "OPTION_KINDS";
        }
        String quote = SectionSegments.compact(item.path("evidenceQuote").asText(""));
        if (numeric && !quote.contains(answer)) {
            return "QUOTE_WITHOUT_ANSWER";
        }
        if (!numeric && quote.length() < MIN_RULE_QUOTE_CHARS) {
            return "QUOTE_TOO_SHORT";
        }
        if (!compactSegment.contains(quote)) {
            return "QUOTE_NOT_IN_SEGMENT";
        }
        var keys = item.path("caseKeys");
        if (keys.isEmpty()) {
            return "NO_CASE";
        }
        for (JsonNode key : keys) {
            if (!caseKeys.contains(key.asText())) {
                return "UNKNOWN_CASE";
            }
        }
        return null;
    }

    ObjectNode schema() {
        var option = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        var op = option.putObject("properties");
        op.putObject("value").put("type", "string");
        var kind = op.putObject("kind").put("type", "string");
        var kinds = kind.putArray("enum");
        for (OptionKind k : OptionKind.values()) {
            kinds.add(k.name());
        }
        op.putObject("correct").put("type", "boolean");
        op.putObject("critical").put("type", "boolean");
        option.putArray("required").add("value").add("kind").add("correct").add("critical");

        var question = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        var qp = question.putObject("properties");
        var type = qp.putObject("type").put("type", "string");
        var types = type.putArray("enum");
        for (QuestionType t : QuestionType.values()) {
            types.add(t.name());
        }
        qp.putObject("questionText").put("type", "string");
        qp.putObject("answer").put("type", "string");
        qp.putObject("options").put("type", "array").set("items", option);
        qp.putObject("answerReason").put("type", "string");
        qp.putObject("evidenceSentence").put("type", "string");
        qp.putObject("evidenceQuote").put("type", "string");
        qp.putObject("caseKeys").put("type", "array").putObject("items").put("type", "string");
        question.putArray("required")
                .add("type")
                .add("questionText")
                .add("answer")
                .add("options")
                .add("answerReason")
                .add("evidenceSentence")
                .add("evidenceQuote")
                .add("caseKeys");

        var root = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        root.putObject("properties").putObject("questions").put("type", "array").set("items", question);
        root.putArray("required").add("questions");
        return root;
    }

    private static <T> T get(Future<T> future) {
        try {
            return future.get();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(failure);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(failure.getCause());
        }
    }
}
