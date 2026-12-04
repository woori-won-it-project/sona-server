package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Request;
import com.sona.api.global.openai.ResponsesClient.Text;
import com.sona.api.global.openai.ResponsesUsage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * section 방식 특약 점수 (이슈 #84, 2단계).
 *
 * <ol>
 *   <li>특약 글을 구간으로 나눠({@link SectionSegments}) 공통 문구 구간을 빼고, 구간마다 판례 검색(사례·해결기준 14 + 결정례 6). 특약별로 점수 높은
 *       사례 {@value #MAX_CASES}건을 모은다
 *   <li>GPT(병렬 최대 {@value #PARALLEL})에 특약 글 + 그 사례를 주고 "이 특약 글에 같은 쟁점이 실제로 적힌 사례"만 고르게 한다. 쟁점 문구는 글자
 *       그대로 받아 코드로 특약 글에 실제로 있는지 확인하고, 없으면 버린다
 *   <li>예외 숫자: 특약 글의 숫자+단위(일·년·%·회·원) 중 남은 글 전체(빼기 블록 제외)에서 1~3번만 나오는 것
 *   <li>점수 = 2 × 서로 다른 쟁점 종류 수 + 예외 숫자 수(최대 {@value #MAX_EXCEPTION_NUMBERS}). 확인된 쟁점이 0개면 0점(제외)
 * </ol>
 */
final class SectionRiderScoring {
    static final int MAX_CASES = 15;
    static final int PARALLEL = 6;
    static final int MAX_EXCEPTION_NUMBERS = 6;
    static final int MIN_QUOTE_CHARS = 4;
    static final int CASE_FIELD_CHARS = 350;
    static final String SCHEMA_NAME = "section_rider_issue";
    private static final Pattern NUMBER_WITH_UNIT =
            Pattern.compile("(?<!\\d)(?<!\\d[.,])\\d[\\d,]*(?:\\.\\d+)?\\s*(?:일|년|%|회|[천백만억]*원)");

    private final ResponsesClient client;
    private final DisputeSearchService search;
    private final ObjectMapper mapper;
    private final String model;
    private final Duration requestTimeout;
    private final String reasoningEffort; // sona.question.section.issue-reasoning-effort, 비면 보내지 않음
    private final String instructions = AnalysisPrompt.read("section_rider_issue_v1.md");

    SectionRiderScoring(
            ResponsesClient client,
            DisputeSearchService search,
            ObjectMapper mapper,
            String model,
            Duration requestTimeout) {
        this(client, search, mapper, model, requestTimeout, null);
    }

    SectionRiderScoring(
            ResponsesClient client,
            DisputeSearchService search,
            ObjectMapper mapper,
            String model,
            Duration requestTimeout,
            String reasoningEffort) {
        this.client = client;
        this.search = search;
        this.mapper = mapper;
        this.model = model;
        this.requestTimeout = requestTimeout;
        this.reasoningEffort = reasoningEffort;
    }

    enum IssueType {
        PAYMENT_CONDITION,
        LIMIT,
        COUNT,
        PERIOD,
        REDUCTION,
        EXCEPTION
    }

    record Issue(IssueType type, String caseKey, String riderQuote) {}

    record Rejected(String caseKey, String issueType, String riderQuote, String reason) {}

    record RiderScore(
            Block block,
            int segments,
            int commonSegments,
            List<String> searchedSegments,
            List<DisputeHit> cases,
            List<Issue> issues,
            List<Rejected> rejected,
            List<String> exceptionNumbers,
            int distinctIssueTypes,
            int score,
            String error) {

        boolean hasIssues() {
            return distinctIssueTypes > 0;
        }
    }

    record Result(List<RiderScore> riders, long searchMs, long judgeMs, int searches, int searchFailures) {
        Result {
            riders = List.copyOf(riders);
        }
    }

    /** 검색을 시작하기 전에 알 수 있는 계획 (실행 전 예상 호출 수용) */
    record Plan(List<Block> riders, List<List<String>> segments, Set<String> common, int searches) {}

    static Plan plan(List<Block> riders) {
        var segments = riders.stream().map(r -> SectionSegments.split(r.text())).toList();
        var common = SectionSegments.common(segments);
        int searches = segments.stream()
                .mapToInt(list -> (int) list.stream()
                        .filter(s -> !common.contains(SectionSegments.commonKey(s)))
                        .count())
                .sum();
        return new Plan(riders, segments, common, searches);
    }

    /** documentText: 남은 글 전체 ({@link SectionScope.Result#remainingText()}, 예외 숫자가 몇 번 나오는지 셀 때) */
    Result score(Plan plan, String documentText, ResponsesUsage usage) {
        var failures = new AtomicInteger();
        long t0 = System.nanoTime();
        List<List<DisputeHit>> casesByRider;
        try (var pool = Executors.newFixedThreadPool(PARALLEL)) {
            casesByRider = new ArrayList<>();
            var futures = new ArrayList<List<Future<List<DisputeHit>>>>();
            for (var segments : plan.segments()) {
                var riderFutures = new ArrayList<Future<List<DisputeHit>>>();
                for (String segment : segments) {
                    if (plan.common().contains(SectionSegments.commonKey(segment))) {
                        continue;
                    }
                    riderFutures.add(pool.submit(() -> {
                        try {
                            return search.search(segment);
                        } catch (BusinessException failure) {
                            failures.incrementAndGet();
                            return List.<DisputeHit>of();
                        }
                    }));
                }
                futures.add(riderFutures);
            }
            for (var riderFutures : futures) {
                casesByRider.add(topCases(
                        riderFutures.stream().map(SectionRiderScoring::get).toList()));
            }
        }
        long t1 = System.nanoTime();
        String compactDocument = SectionSegments.compact(documentText);
        var scores = new ArrayList<RiderScore>();
        try (var pool = Executors.newFixedThreadPool(PARALLEL)) {
            var futures = new ArrayList<Future<RiderScore>>();
            for (int i = 0; i < plan.riders().size(); i++) {
                int index = i;
                Callable<RiderScore> task = () -> judge(plan, index, casesByRider.get(index), compactDocument, usage);
                futures.add(pool.submit(task));
            }
            futures.forEach(f -> scores.add(get(f)));
        }
        long t2 = System.nanoTime();
        return new Result(scores, (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, plan.searches(), failures.get());
    }

    private RiderScore judge(
            Plan plan, int index, List<DisputeHit> cases, String compactDocument, ResponsesUsage usage) {
        Block rider = plan.riders().get(index);
        var segments = plan.segments().get(index);
        var searched = segments.stream()
                .filter(s -> !plan.common().contains(SectionSegments.commonKey(s)))
                .toList();
        var numbers = exceptionNumbers(rider.text(), compactDocument);
        var issues = new ArrayList<Issue>();
        var rejected = new ArrayList<Rejected>();
        String error = null;
        if (!cases.isEmpty()) {
            var response = client.respond(new Request(
                    model,
                    instructions,
                    List.of(new Text(input(rider, cases))),
                    SCHEMA_NAME,
                    schema(),
                    requestTimeout,
                    usage,
                    reasoningEffort));
            if (response instanceof Completed completed) {
                error = verify(completed.json(), rider.text(), cases, issues, rejected);
            } else {
                error = response.getClass().getSimpleName();
            }
        }
        var types = EnumSet.noneOf(IssueType.class);
        issues.forEach(issue -> types.add(issue.type()));
        int score = types.isEmpty() ? 0 : 2 * types.size() + Math.min(numbers.size(), MAX_EXCEPTION_NUMBERS);
        return new RiderScore(
                rider,
                segments.size(),
                segments.size() - searched.size(),
                searched,
                cases,
                List.copyOf(issues),
                List.copyOf(rejected),
                numbers,
                types.size(),
                score,
                error);
    }

    /** 구간 검색 결과를 합쳐 사례마다 가장 높은 점수만 남기고 점수 순 상위 MAX_CASES 건 */
    static List<DisputeHit> topCases(List<List<DisputeHit>> results) {
        Map<Long, DisputeHit> best = new LinkedHashMap<>();
        for (var hits : results) {
            for (var hit : hits) {
                best.merge(hit.disputeCaseId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
            }
        }
        return best.values().stream()
                .sorted(Comparator.comparingDouble(DisputeHit::score)
                        .reversed()
                        .thenComparingLong(DisputeHit::disputeCaseId))
                .limit(MAX_CASES)
                .toList();
    }

    /** 특약 글의 숫자+단위 중 남은 글 전체에서 1~3번만 나오는 것 (공백 무시, 앞에 숫자가 붙은 경우는 다른 숫자로 봄) */
    static List<String> exceptionNumbers(String riderText, String compactDocument) {
        var found = new LinkedHashSet<String>();
        Matcher m = NUMBER_WITH_UNIT.matcher(SectionSegments.compact(riderText));
        while (m.find()) {
            found.add(m.group());
        }
        var result = new ArrayList<String>();
        for (String token : found) {
            var counter = Pattern.compile("(?<!\\d)(?<!\\d[.,])" + Pattern.quote(token))
                    .matcher(compactDocument);
            int count = 0;
            while (counter.find()) {
                count++;
            }
            if (count >= 1 && count <= 3) {
                result.add(token);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 특약 글 전체 + 사례마다 caseKey·종류와 제목·소비자 주장·쟁점·판단 이유를 각 {@value #CASE_FIELD_CHARS}자까지만 (동하 방식).
     * 판단 이유 전문(평균 2천 자, 최대 2만 7천 자)을 그대로 넣으면 입력이 14배로 커진다.
     */
    String input(Block rider, List<DisputeHit> cases) {
        var sb = new StringBuilder("특약 글:\n").append(rider.text()).append("\n\n분쟁 사례 목록:\n");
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
            if (text.length() > CASE_FIELD_CHARS) {
                text = text.substring(0, CASE_FIELD_CHARS);
            }
            sb.append('\n').append(label).append(": ").append(text);
        }
    }

    String verify(String json, String riderText, List<DisputeHit> cases, List<Issue> issues, List<Rejected> rejected) {
        Set<String> caseKeys = new LinkedHashSet<>();
        cases.forEach(c -> caseKeys.add(c.caseKey()));
        String compactRider = SectionSegments.compact(riderText);
        JsonNode root;
        try {
            root = new AnalysisJson(mapper).read(json);
        } catch (BusinessException failure) {
            return "INVALID_JSON";
        }
        if (root == null || root.size() != 1 || !root.path("issues").isArray()) {
            return "INVALID_MODEL_RESPONSE";
        }
        boolean malformed = false;
        for (JsonNode item : root.path("issues")) {
            String caseKey = item.path("caseKey").asText("");
            String type = item.path("issueType").asText("");
            String quote = item.path("riderQuote").asText("");
            if (!item.isObject()
                    || item.size() != 3
                    || !item.path("caseKey").isTextual()
                    || !item.path("issueType").isTextual()
                    || !item.path("riderQuote").isTextual()) {
                malformed = true;
                rejected.add(new Rejected(caseKey, type, quote, "INVALID_MODEL_RESPONSE"));
                continue;
            }
            String compactQuote = SectionSegments.compact(quote);
            IssueType issueType;
            try {
                issueType = IssueType.valueOf(type);
            } catch (IllegalArgumentException unknown) {
                malformed = true;
                rejected.add(new Rejected(caseKey, type, quote, "UNKNOWN_ISSUE_TYPE"));
                continue;
            }
            if (!caseKeys.contains(caseKey)) {
                rejected.add(new Rejected(caseKey, type, quote, "UNKNOWN_CASE"));
            } else if (compactQuote.length() < MIN_QUOTE_CHARS) {
                rejected.add(new Rejected(caseKey, type, quote, "QUOTE_TOO_SHORT"));
            } else if (!compactRider.contains(compactQuote)) {
                rejected.add(new Rejected(caseKey, type, quote, "QUOTE_NOT_IN_RIDER"));
            } else {
                issues.add(new Issue(issueType, caseKey, quote));
            }
        }
        return malformed ? "INVALID_MODEL_RESPONSE" : null;
    }

    ObjectNode schema() {
        var issue = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        var props = issue.putObject("properties");
        props.putObject("caseKey").put("type", "string");
        var type = props.putObject("issueType").put("type", "string");
        var values = type.putArray("enum");
        for (IssueType t : IssueType.values()) {
            values.add(t.name());
        }
        props.putObject("riderQuote").put("type", "string");
        issue.putArray("required").add("caseKey").add("issueType").add("riderQuote");
        var root = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        root.putObject("properties").putObject("issues").put("type", "array").set("items", issue);
        root.putArray("required").add("issues");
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
