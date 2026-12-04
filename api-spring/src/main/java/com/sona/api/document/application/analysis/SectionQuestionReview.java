package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Option;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Question;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.QuestionType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Request;
import com.sona.api.global.openai.ResponsesClient.Text;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.persona.ai.PersonaAi;
import com.sona.api.persona.ai.PersonaAi.OptionView;
import com.sona.api.persona.ai.PersonaAi.PersonaAnswer;
import com.sona.api.persona.ai.PersonaAi.QuestionWithOptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * section 방식 3-3: 구간별로 만든 문항을 검사·합치기·심사·찍기 검사로 거르고 최종 8~10개를 고른다 (이슈 #84).
 *
 * <ol>
 *   <li>코드 검사: 보기 길이 균형(가장 긴 ÷ 가장 짧은 > {@value #MAX_OPTION_LENGTH_RATIO} 이면 OPTION_LENGTH), 업계 공통 주제(정답에
 *       공통 숫자나 "보장개시일"이 있거나, 근거 문구가 보장개시일을 정의하면 COMMON_TOPIC. "보장개시일 이후", "보장개시일부터 2년"처럼
 *       기준 시점으로만 쓰이면 남긴다, 이슈 #121)
 *   <li>같은 사실 합치기(DUPLICATE)와 정답 노출(ANSWER_LEAK): 앞 문항을 남긴다
 *   <li>품질 심사: GPT 문항당 1회(병렬 {@value #PARALLEL}), 5항목 1~5점. 명확성 또는 근거 충분성이 2점 이하면 탈락
 *   <li>찍기 검사: 페르소나 답변(설명서·메모 없이 질문+보기만), 회차마다 페르소나·보기 순서를 바꿔 {@value #GUESS_TRIALS}회 병렬. 찍기율 80% 초과
 *       탈락(GUESSABLE)
 *   <li>최종 고르기: 심사 합계 순, 찍기율 난이도(≤35% 어려움·≥55% 쉬움) 섞기, 특약당 최대 2개, 숫자형 최소 2개, 8~10개
 * </ol>
 */
final class SectionQuestionReview {
    static final double MAX_OPTION_LENGTH_RATIO = 2.0;
    static final String COMMON_TOPIC_WORD = "보장개시일";
    /** 근거 문구가 보장개시일 자체를 정의하는 경우 (공백을 뺀 글 기준). "이후"·"로부터"는 기준 시점이라 제외 */
    static final Pattern COMMON_TOPIC_DEFINITION = Pattern.compile("보장개시일(은|는|까지|이(?!후)|로(?!부터))");

    static final int MIN_LEAK_ANSWER_CHARS = 3;
    static final int PARALLEL = 6;
    static final int MIN_PASSING_SCORE = 3;
    static final int GUESS_TRIALS = 10;
    static final double MAX_GUESS_RATE = 0.8;
    static final double HARD_MAX_RATE = 0.35;
    static final double EASY_MIN_RATE = 0.55;
    static final int FINAL_MIN = 8;
    static final int FINAL_MAX = 10;
    static final int MAX_PER_TARGET = 2;
    static final int MIN_NUMERIC = 2;
    static final String SCHEMA_NAME = "section_question_review";
    static final String NO_MEMO = "(기억나는 내용이 없음)";

    private SectionQuestionReview() {}

    /** id: 3-2 결과 안 순서(1부터), target: 대상(블록 제목 = 특약 이름) */
    static final String JUDGE_FAILED = "JUDGE_FAILED";

    record Item(int id, String target, Question question) {}

    record Drop(int id, String stage, String reason) {}

    record Stage(List<Item> kept, List<Drop> dropped) {}

    record Score(int score, String reason) {}

    record Scores(Score clarity, Score evidence, Score dispute, Score importance, Score noLeading) {
        int total() {
            return clarity.score() + evidence.score() + dispute.score() + importance.score() + noLeading.score();
        }
    }

    enum Difficulty {
        HARD,
        MEDIUM,
        EASY
    }

    record Guess(int trials, int correct, double rate, Difficulty difficulty) {}

    record Reviewed(Item item, Scores scores, Guess guess) {}

    /** 사례 caseKey → GPT 에 보여줄 요약 (제목·소비자 주장·쟁점·판단 이유) */
    record CaseInfo(String caseKey, String title, String complaint, String issue, String reason) {}

    // ---------------------------------------------------------------- 1. 코드 검사

    /** 숫자형만 쓰기에서 뺀 이유 (이슈 #131) */
    static final String NOT_NUMERIC = "NOT_NUMERIC";

    /**
     * 숫자형(NUMERIC)만 남긴다 (설정 {@code sona.question.section.numeric-only}, 이슈 #131). 조건형·대상형은 보기가 문장이라 정답만 길고
     * 구체적이어서 읽지 않아도 고를 수 있고, 치명적 오해를 숫자처럼 분명하게 재기 어렵다. dropped 에는 이번에 뺀 문항만 담는다
     */
    static Stage numericOnly(List<Item> items) {
        var kept = new ArrayList<Item>();
        var dropped = new ArrayList<Drop>();
        for (Item item : items) {
            if (item.question().type() == QuestionType.NUMERIC) {
                kept.add(item);
            } else {
                dropped.add(new Drop(item.id(), "CODE", NOT_NUMERIC));
            }
        }
        return new Stage(kept, dropped);
    }

    static Stage codeChecks(List<Item> items, Set<String> commonNumbers) {
        var kept = new ArrayList<Item>();
        var dropped = new ArrayList<Drop>();
        for (Item item : items) {
            String reason = codeProblem(item.question(), commonNumbers);
            if (reason == null) {
                kept.add(item);
            } else {
                dropped.add(new Drop(item.id(), "CODE", reason));
            }
        }
        return new Stage(kept, dropped);
    }

    static String codeProblem(Question q, Set<String> commonNumbers) {
        var lengths = q.options().stream()
                .mapToInt(o -> SectionSegments.compact(o.value()).length())
                .summaryStatistics();
        if (lengths.getMin() == 0 || (double) lengths.getMax() / lengths.getMin() > MAX_OPTION_LENGTH_RATIO) {
            return "OPTION_LENGTH";
        }
        String answer = SectionSegments.compact(q.answer());
        String quote = SectionSegments.compact(q.evidenceQuote());
        // 묻는 것(정답)이 업계 공통이거나 근거가 보장개시일을 정의할 때만 뺀다. 근거에 기준 시점으로 나온 것만으로는 빼지 않는다 (#121)
        boolean common = answer.contains(COMMON_TOPIC_WORD)
                || COMMON_TOPIC_DEFINITION.matcher(quote).find()
                || commonNumbers.stream().anyMatch(answer::contains);
        return common ? "COMMON_TOPIC" : null;
    }

    // ---------------------------------------------------------------- 2. 합치기·정답 노출

    static Stage merge(List<Item> items) {
        var kept = new ArrayList<Item>();
        var dropped = new ArrayList<Drop>();
        for (Item item : items) {
            Item same = kept.stream().filter(k -> sameFact(k, item)).findFirst().orElse(null);
            if (same != null) {
                dropped.add(new Drop(item.id(), "MERGE", "DUPLICATE"));
                continue;
            }
            String text = SectionSegments.compact(item.question().questionText());
            boolean leak = kept.stream()
                    .map(k -> SectionSegments.compact(k.question().answer()))
                    .anyMatch(a -> a.length() >= MIN_LEAK_ANSWER_CHARS && text.contains(a));
            if (leak) {
                dropped.add(new Drop(item.id(), "MERGE", "ANSWER_LEAK"));
                continue;
            }
            kept.add(item);
        }
        return new Stage(kept, dropped);
    }

    /** 정답이 같고 + 대상이 같고 + (근거 문구가 겹치거나 질문 낱말 절반 이상 같음) */
    static boolean sameFact(Item a, Item b) {
        if (!SectionSegments.compact(a.question().answer())
                        .equals(SectionSegments.compact(b.question().answer()))
                || !a.target().equals(b.target())) {
            return false;
        }
        String qa = SectionSegments.compact(a.question().evidenceQuote());
        String qb = SectionSegments.compact(b.question().evidenceQuote());
        boolean quoteOverlap = !qa.isEmpty() && !qb.isEmpty() && (qa.contains(qb) || qb.contains(qa));
        return quoteOverlap
                || wordOverlap(a.question().questionText(), b.question().questionText()) >= 0.5;
    }

    /** 띄어쓰기 낱말 기준, 짧은 쪽 낱말 중 겹치는 비율 */
    static double wordOverlap(String a, String b) {
        Set<String> wa = words(a);
        Set<String> wb = words(b);
        if (wa.isEmpty() || wb.isEmpty()) {
            return 0;
        }
        var common = new HashSet<>(wa);
        common.retainAll(wb);
        return (double) common.size() / Math.min(wa.size(), wb.size());
    }

    private static Set<String> words(String text) {
        return Arrays.stream(text.split("\\s+"))
                .map(w -> w.replaceAll("[\\p{Punct}“”‘’·]", ""))
                .filter(w -> !w.isEmpty())
                .collect(Collectors.toSet());
    }

    // ---------------------------------------------------------------- 3. 품질 심사

    static final class Judge {
        private final ResponsesClient client;
        private final ObjectMapper mapper;
        private final String model;
        private final Duration requestTimeout;
        private final String reasoningEffort;
        private final String instructions = AnalysisPrompt.read("section_question_review_v1.md");

        Judge(
                ResponsesClient client,
                ObjectMapper mapper,
                String model,
                Duration requestTimeout,
                String reasoningEffort) {
            this.client = client;
            this.mapper = mapper;
            this.model = model;
            this.requestTimeout = requestTimeout;
            this.reasoningEffort = reasoningEffort;
        }

        /** 점수를 못 받은 문항(응답 실패·형식 오류)은 결과 Map 에 없고 dropped 에 JUDGE_FAILED 로 남는다 */
        Map<Integer, Scores> judge(
                List<Item> items, Function<String, CaseInfo> cases, ResponsesUsage usage, List<Drop> dropped) {
            var scores = new LinkedHashMap<Integer, Scores>();
            try (var pool = Executors.newFixedThreadPool(PARALLEL)) {
                var futures = new LinkedHashMap<Integer, Future<Scores>>();
                for (Item item : items) {
                    futures.put(item.id(), pool.submit(() -> judgeOne(item, cases, usage)));
                }
                futures.forEach((id, f) -> {
                    Scores s = get(f);
                    if (s == null) {
                        dropped.add(new Drop(id, "JUDGE", JUDGE_FAILED));
                    } else {
                        scores.put(id, s);
                    }
                });
            }
            return scores;
        }

        private Scores judgeOne(Item item, Function<String, CaseInfo> cases, ResponsesUsage usage) {
            var response = client.respond(new Request(
                    model,
                    instructions,
                    List.of(new Text(input(item, cases))),
                    SCHEMA_NAME,
                    schema(),
                    requestTimeout,
                    usage,
                    reasoningEffort));
            if (!(response instanceof Completed completed)) {
                return null;
            }
            try {
                JsonNode root = new AnalysisJson(mapper).read(completed.json());
                if (root == null) {
                    return null;
                }
                AnalysisJson.requireFields(root, "clarity", "evidence", "dispute", "importance", "noLeading");
                return new Scores(
                        score(root, "clarity"),
                        score(root, "evidence"),
                        score(root, "dispute"),
                        score(root, "importance"),
                        score(root, "noLeading"));
            } catch (BusinessException invalid) {
                return null;
            }
        }

        private static Score score(JsonNode root, String field) {
            var criterion = root.path(field);
            AnalysisJson.requireFields(criterion, "score", "reason");
            var score = criterion.path("score");
            var reason = criterion.path("reason");
            if (!score.isIntegralNumber()
                    || !score.canConvertToInt()
                    || score.intValue() < 1
                    || score.intValue() > 5
                    || !reason.isTextual()) {
                throw AnalysisJson.invalid();
            }
            return new Score(score.intValue(), reason.textValue());
        }

        String input(Item item, Function<String, CaseInfo> cases) {
            Question q = item.question();
            var sb = new StringBuilder("유형: ")
                    .append(q.type())
                    .append("\n대상: ")
                    .append(item.target())
                    .append("\n질문: ")
                    .append(q.questionText())
                    .append("\n보기:\n");
            for (Option o : q.options()) {
                sb.append("- ")
                        .append(o.value())
                        .append(" (")
                        .append(o.kind())
                        .append(o.correct() ? ", 정답" : "")
                        .append(o.critical() ? ", critical" : "")
                        .append(")\n");
            }
            sb.append("정답: ")
                    .append(q.answer())
                    .append("\n정답 이유: ")
                    .append(q.answerReason())
                    .append("\n근거 문장: ")
                    .append(q.evidenceSentence())
                    .append("\n근거 문구: ")
                    .append(q.evidenceQuote())
                    .append("\n\n근거 사례:\n");
            for (String key : q.caseKeys()) {
                CaseInfo c = cases.apply(key);
                if (c == null) {
                    continue;
                }
                sb.append("\ncaseKey=").append(key);
                append(sb, "제목", c.title());
                append(sb, "소비자 주장", c.complaint());
                append(sb, "쟁점", c.issue());
                append(sb, "판단 이유", c.reason());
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

        ObjectNode schema() {
            var root = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
            var props = root.putObject("properties");
            var required = root.putArray("required");
            for (String field : List.of("clarity", "evidence", "dispute", "importance", "noLeading")) {
                var item = props.putObject(field).put("type", "object").put("additionalProperties", false);
                var p = item.putObject("properties");
                p.putObject("score").put("type", "integer");
                p.putObject("reason").put("type", "string");
                item.putArray("required").add("score").add("reason");
                required.add(field);
            }
            return root;
        }
    }

    /** 명확성 또는 근거 충분성이 2점 이하면 탈락 */
    static String scoreProblem(Scores s) {
        if (s.clarity().score() < MIN_PASSING_SCORE) {
            return "LOW_CLARITY";
        }
        if (s.evidence().score() < MIN_PASSING_SCORE) {
            return "LOW_EVIDENCE";
        }
        return null;
    }

    // ---------------------------------------------------------------- 4. 찍기 검사

    /**
     * 회차마다 페르소나 카드 하나와 보기 순서를 바꿔, 남은 문항을 한 번에 묻는다 ({@value #GUESS_TRIALS}회 병렬). 메모는 비운다(설명서를 읽지 않은 상태).
     * 답이 없는 문항은 틀린 것으로 센다.
     */
    static Map<Integer, Guess> guess(List<Item> items, PersonaAi persona, List<String> cards, long seed) {
        var correct = new HashMap<Integer, Integer>();
        items.forEach(i -> correct.put(i.id(), 0));
        try (var pool = Executors.newFixedThreadPool(GUESS_TRIALS)) {
            var futures = new ArrayList<Future<Map<Integer, Boolean>>>();
            for (int trial = 0; trial < GUESS_TRIALS; trial++) {
                var random = new Random(seed + trial);
                String card = cards.get(random.nextInt(cards.size()));
                var questions = new ArrayList<QuestionWithOptions>();
                var answerKeys = new HashMap<Integer, String>();
                for (Item item : items) {
                    var options = new ArrayList<>(item.question().options());
                    Collections.shuffle(options, random);
                    var views = new ArrayList<OptionView>();
                    for (int i = 0; i < options.size(); i++) {
                        String key = String.valueOf((char) ('A' + i));
                        views.add(new OptionView(key, options.get(i).value()));
                        if (options.get(i).correct()) {
                            answerKeys.put(item.id(), key);
                        }
                    }
                    questions.add(
                            new QuestionWithOptions(item.id(), item.question().questionText(), views));
                }
                futures.add(pool.submit(() -> {
                    var result = new HashMap<Integer, Boolean>();
                    for (PersonaAnswer a : persona.answer(card, NO_MEMO, questions)) {
                        int id = (int) a.questionId();
                        result.put(id, a.choice() != null && a.choice().equals(answerKeys.get(id)));
                    }
                    return result;
                }));
            }
            for (var f : futures) {
                get(f).forEach((id, ok) -> {
                    if (ok && correct.containsKey(id)) {
                        correct.merge(id, 1, Integer::sum);
                    }
                });
            }
        }
        var out = new LinkedHashMap<Integer, Guess>();
        for (Item item : items) {
            int c = correct.get(item.id());
            double rate = (double) c / GUESS_TRIALS;
            out.put(item.id(), new Guess(GUESS_TRIALS, c, rate, difficulty(rate)));
        }
        return out;
    }

    /** 찍기율이 낮을수록 설명서를 읽어야 맞히는 문항: ≤35% 어려움, ≥55% 쉬움 */
    static Difficulty difficulty(double guessRate) {
        if (guessRate <= HARD_MAX_RATE) {
            return Difficulty.HARD;
        }
        return guessRate >= EASY_MIN_RATE ? Difficulty.EASY : Difficulty.MEDIUM;
    }

    // ---------------------------------------------------------------- 5. 최종 고르기

    /**
     * 심사 합계 점수 순(같으면 찍기율 낮은 순)으로 난이도별 줄을 만들고 어려움·중간·쉬움을 번갈아 뽑는다. 특약(대상)당 최대 {@value
     * #MAX_PER_TARGET}개, 최대 {@value #FINAL_MAX}개. 숫자형이 {@value #MIN_NUMERIC}개보다 적으면 남은 숫자형 중 점수 높은 것을, 고른 것 중
     * 점수가 가장 낮은 숫자형 아닌 문항과 바꾼다. 남은 문항이 {@value #FINAL_MIN}개보다 적으면 모두 고른다.
     */
    static List<Reviewed> select(List<Reviewed> candidates) {
        Comparator<Reviewed> order = Comparator.comparingInt(
                        (Reviewed r) -> r.scores().total())
                .reversed()
                .thenComparingDouble(r -> r.guess().rate())
                .thenComparingInt(r -> r.item().id());
        if (candidates.size() < FINAL_MIN) {
            // 하한보다 적으면 특약당 제한 없이 모두 (이슈 #124: 특약 구분 없는 문서에서 6개 중 3개만 남던 문제)
            return candidates.stream().sorted(order).toList();
        }
        var queues = new LinkedHashMap<Difficulty, ArrayList<Reviewed>>();
        for (Difficulty d : Difficulty.values()) {
            queues.put(
                    d,
                    candidates.stream()
                            .filter(r -> r.guess().difficulty() == d)
                            .sorted(order)
                            .collect(Collectors.toCollection(ArrayList::new)));
        }
        var chosen = new ArrayList<Reviewed>();
        var perTarget = new HashMap<String, Integer>();
        boolean progressed = true;
        while (chosen.size() < FINAL_MAX && progressed) {
            progressed = false;
            for (Difficulty d : Difficulty.values()) {
                if (chosen.size() >= FINAL_MAX) {
                    break;
                }
                var queue = queues.get(d);
                while (!queue.isEmpty()) {
                    Reviewed next = queue.removeFirst();
                    if (perTarget.getOrDefault(next.item().target(), 0) < MAX_PER_TARGET) {
                        chosen.add(next);
                        perTarget.merge(next.item().target(), 1, Integer::sum);
                        progressed = true;
                        break;
                    }
                }
            }
        }
        // 숫자형 최소 개수 맞추기
        var spareNumeric = candidates.stream()
                .filter(r -> r.item().question().type() == QuestionType.NUMERIC && !chosen.contains(r))
                .sorted(order)
                .collect(Collectors.toCollection(ArrayList::new));
        while (numeric(chosen) < MIN_NUMERIC && !spareNumeric.isEmpty()) {
            Reviewed add = spareNumeric.removeFirst();
            var replaceable = chosen.stream()
                    .filter(r -> r.item().question().type() != QuestionType.NUMERIC)
                    .filter(r -> r.item().target().equals(add.item().target())
                            || perTarget.getOrDefault(add.item().target(), 0) < MAX_PER_TARGET)
                    .max(order)
                    .orElse(null);
            if (chosen.size() < FINAL_MAX && perTarget.getOrDefault(add.item().target(), 0) < MAX_PER_TARGET) {
                chosen.add(add);
                perTarget.merge(add.item().target(), 1, Integer::sum);
            } else if (replaceable != null) {
                chosen.remove(replaceable);
                perTarget.merge(replaceable.item().target(), -1, Integer::sum);
                chosen.add(add);
                perTarget.merge(add.item().target(), 1, Integer::sum);
            }
        }
        chosen.sort(order);
        return List.copyOf(chosen);
    }

    private static long numeric(List<Reviewed> list) {
        return list.stream()
                .filter(r -> r.item().question().type() == QuestionType.NUMERIC)
                .count();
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
