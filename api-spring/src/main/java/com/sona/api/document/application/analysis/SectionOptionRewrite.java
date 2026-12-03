package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Option;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.OptionKind;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Question;
import com.sona.api.document.application.analysis.SectionQuestionReview.CaseInfo;
import com.sona.api.document.application.analysis.SectionQuestionReview.Drop;
import com.sona.api.document.application.analysis.SectionQuestionReview.Item;
import com.sona.api.document.application.analysis.SectionQuestionReview.Reviewed;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Request;
import com.sona.api.global.openai.ResponsesClient.Text;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.persona.ai.PersonaAi;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * section 방식 오답 다시 쓰기 (이슈 #107, 설정 sona.question.section.rewrite.enabled, 기본 켜짐 #131).
 *
 * <p>설명서를 읽지 않아도 꽤 맞히는 문항(찍기율 {@value #MIN_RATE} 초과 {@value SectionQuestionReview#MAX_GUESS_RATE} 이하)의 오답 보기만
 * 다시 쓴다. 질문 글·정답·근거는 그대로다.
 *
 * <ol>
 *   <li>대상: 찍기율 높은 순(같으면 심사 합계 높은 순) 최대 {@value #MAX_QUESTIONS}문항, 문항당 GPT 1회 (병렬 {@value #PARALLEL})
 *   <li>코드 확인: 오답이 정답·서로·지금 오답과 다르고 정답을 담지 않으며, 3-3 코드 검사(보기 길이 균형·공통 주제)를 통과해야 한다
 *   <li>찍기 재검사: 바뀐 문항만 모아 같은 시드로 1번 (페르소나 {@value SectionQuestionReview#GUESS_TRIALS}회). 찍기율이 낮아진 문항만 채택
 *   <li>품질 재심사: 채택한 문항만 1번. 명확성 또는 근거 충분성이 2점 이하(또는 심사 실패)면 원래 문항으로 되돌린다 (새 오답이 정답과 같은 뜻이 되는 경우 방지)
 * </ol>
 */
final class SectionOptionRewrite {
    static final double MIN_RATE = 0.4;
    static final int MAX_QUESTIONS = 8;
    static final int PARALLEL = 6;
    static final String SCHEMA_NAME = "section_option_rewrite";

    /**
     * reviewed: 입력과 같은 순서, 채택한 문항만 바뀜. notes: 문항별 결과(REWRITE_FAILED, UNCHANGED, CODE_*, NOT_IMPROVED,
     * REJUDGE_LOW_CLARITY ...)
     */
    record Outcome(
            List<Reviewed> reviewed,
            int targets,
            int rewritten,
            int rechecked,
            int improved,
            int adopted,
            List<Drop> notes) {}

    private final ResponsesClient client;
    private final ObjectMapper mapper;
    private final String model;
    private final Duration requestTimeout;
    private final String reasoningEffort;
    private final Set<String> commonNumbers;
    private final String instructions = AnalysisPrompt.read("section_option_rewrite_v1.md");

    SectionOptionRewrite(
            ResponsesClient client,
            ObjectMapper mapper,
            String model,
            Duration requestTimeout,
            String reasoningEffort,
            Set<String> commonNumbers) {
        this.client = client;
        this.mapper = mapper;
        this.model = model;
        this.requestTimeout = requestTimeout;
        this.reasoningEffort = reasoningEffort;
        this.commonNumbers = commonNumbers;
    }

    static List<Reviewed> targets(List<Reviewed> reviewed) {
        return reviewed.stream()
                .filter(r -> r.guess().rate() > MIN_RATE && r.guess().rate() <= SectionQuestionReview.MAX_GUESS_RATE)
                .sorted(Comparator.comparingDouble((Reviewed r) -> r.guess().rate())
                        .reversed()
                        .thenComparing(Comparator.comparingInt(
                                        (Reviewed r) -> r.scores().total())
                                .reversed())
                        .thenComparingInt(r -> r.item().id()))
                .limit(MAX_QUESTIONS)
                .toList();
    }

    Outcome rewrite(
            List<Reviewed> reviewed,
            Function<String, CaseInfo> cases,
            PersonaAi persona,
            List<String> cards,
            SectionQuestionReview.Judge judge,
            ResponsesUsage usage) {
        var targets = targets(reviewed);
        var notes = new ArrayList<Drop>();
        if (targets.isEmpty()) {
            return new Outcome(reviewed, 0, 0, 0, 0, 0, notes);
        }
        // 1. GPT 다시 쓰기 + 코드 확인
        var candidates = new LinkedHashMap<Integer, Item>();
        int rewritten = 0;
        try (var pool = Executors.newFixedThreadPool(PARALLEL)) {
            var futures = new LinkedHashMap<Reviewed, Future<Question>>();
            for (Reviewed r : targets) {
                futures.put(r, pool.submit(() -> rewriteOne(r, cases, usage)));
            }
            for (var e : futures.entrySet()) {
                Reviewed original = e.getKey();
                Question q = get(e.getValue());
                if (q == null) {
                    notes.add(new Drop(original.item().id(), "REWRITE", "REWRITE_FAILED"));
                    continue;
                }
                rewritten++;
                String problem = problem(original.item().question(), q);
                if (problem != null) {
                    notes.add(new Drop(original.item().id(), "REWRITE", problem));
                    continue;
                }
                candidates.put(
                        original.item().id(),
                        new Item(original.item().id(), original.item().target(), q));
            }
        }
        if (candidates.isEmpty()) {
            return new Outcome(reviewed, targets.size(), rewritten, 0, 0, 0, notes);
        }
        // 2. 바뀐 문항만 찍기 재검사 (같은 시드 = 같은 페르소나·회차)
        var guesses = SectionQuestionReview.guess(
                List.copyOf(candidates.values()), persona, cards, SectionQuestionPipeline.GUESS_SEED);
        var byId = new HashMap<Integer, Reviewed>();
        reviewed.forEach(r -> byId.put(r.item().id(), r));
        var improved = new ArrayList<Item>();
        for (Item item : candidates.values()) {
            var before = byId.get(item.id()).guess();
            var after = guesses.get(item.id());
            if (after.rate() < before.rate()) {
                improved.add(item);
            } else {
                notes.add(new Drop(item.id(), "REWRITE", "NOT_IMPROVED"));
            }
        }
        // 3. 채택한 문항만 품질 재심사. 명확성·근거 충분성 2점 이하면 되돌린다
        var adopted = new HashMap<Integer, Reviewed>();
        if (!improved.isEmpty()) {
            var judgeNotes = new ArrayList<Drop>();
            var scores = judge.judge(improved, cases, usage, judgeNotes);
            for (Item item : improved) {
                var s = scores.get(item.id());
                if (s == null) {
                    notes.add(new Drop(item.id(), "REWRITE", "REJUDGE_FAILED"));
                    continue;
                }
                String problem = SectionQuestionReview.scoreProblem(s);
                if (problem != null) {
                    notes.add(new Drop(item.id(), "REWRITE", "REJUDGE_" + problem));
                    continue;
                }
                adopted.put(item.id(), new Reviewed(item, s, guesses.get(item.id())));
                notes.add(new Drop(item.id(), "REWRITE", "ADOPTED"));
            }
        }
        var out = reviewed.stream()
                .map(r -> adopted.getOrDefault(r.item().id(), r))
                .toList();
        return new Outcome(
                out, targets.size(), rewritten, candidates.size(), improved.size(), adopted.size(), List.copyOf(notes));
    }

    /** 새 문항이 쓸 수 없으면 이유, 쓸 수 있으면 null */
    String problem(Question before, Question after) {
        String answer = SectionSegments.compact(before.answer());
        var oldWrong = before.options().stream()
                .filter(o -> !o.correct())
                .map(o -> SectionSegments.compact(o.value()))
                .toList();
        var newWrong = after.options().stream()
                .filter(o -> !o.correct())
                .map(o -> SectionSegments.compact(o.value()))
                .toList();
        if (newWrong.size() != 2 || newWrong.stream().anyMatch(String::isEmpty)) {
            return "INVALID_OPTIONS";
        }
        if (Set.copyOf(newWrong).equals(Set.copyOf(oldWrong))) {
            return "UNCHANGED";
        }
        if (newWrong.get(0).equals(newWrong.get(1))) {
            return "SAME_WRONG_OPTIONS";
        }
        boolean longAnswer = answer.length() >= SectionQuestionReview.MIN_LEAK_ANSWER_CHARS;
        if (newWrong.stream().anyMatch(w -> w.equals(answer) || (longAnswer && w.contains(answer)))) {
            return "WRONG_EQUALS_ANSWER";
        }
        String code = SectionQuestionReview.codeProblem(after, commonNumbers);
        return code == null ? null : "CODE_" + code;
    }

    private Question rewriteOne(Reviewed r, Function<String, CaseInfo> cases, ResponsesUsage usage) {
        Question q = r.item().question();
        var response = client.respond(new Request(
                model,
                instructions,
                List.of(new Text(input(r, cases))),
                SCHEMA_NAME,
                schema(),
                requestTimeout,
                usage,
                reasoningEffort));
        if (!(response instanceof Completed completed)) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(completed.json());
            var byKind = new HashMap<OptionKind, Option>();
            for (JsonNode o : root.path("options")) {
                var kind = OptionKind.valueOf(o.path("kind").asText());
                if (kind == OptionKind.ANSWER || byKind.containsKey(kind)) {
                    return null;
                }
                byKind.put(
                        kind,
                        new Option(
                                o.path("value").asText("").strip(),
                                kind,
                                false,
                                o.path("critical").asBoolean()));
            }
            if (!byKind.containsKey(OptionKind.CONSUMER_BELIEF) || !byKind.containsKey(OptionKind.OTHER_TARGET)) {
                return null;
            }
            // 보기 순서는 원래 문항 그대로 (정답 보기는 그대로 두고 오답만 같은 종류 자리에 바꿔 넣는다)
            var options = q.options().stream()
                    .map(o -> o.correct() ? o : byKind.getOrDefault(o.kind(), o))
                    .toList();
            return new Question(
                    q.type(),
                    q.questionText(),
                    q.answer(),
                    options,
                    q.answerReason(),
                    q.evidenceSentence(),
                    q.evidenceQuote(),
                    q.caseKeys());
        } catch (Exception invalid) {
            return null;
        }
    }

    String input(Reviewed r, Function<String, CaseInfo> cases) {
        Question q = r.item().question();
        var sb = new StringBuilder("유형: ")
                .append(q.type())
                .append("\n대상: ")
                .append(r.item().target())
                .append("\n질문: ")
                .append(q.questionText())
                .append("\n정답: ")
                .append(q.answer())
                .append("\n지금 오답:\n");
        for (Option o : q.options()) {
            if (!o.correct()) {
                sb.append("- ")
                        .append(o.value())
                        .append(" (")
                        .append(o.kind())
                        .append(o.critical() ? ", critical" : "")
                        .append(")\n");
            }
        }
        sb.append("근거 문구: ")
                .append(q.evidenceQuote())
                .append("\n\n설명서를 읽지 않은 사람에게 물은 결과: ")
                .append(r.guess().trials())
                .append("번 중 ")
                .append(r.guess().correct())
                .append("번 정답\n\n근거 사례:\n");
        for (String key : q.caseKeys()) {
            CaseInfo c = cases.apply(key);
            if (c == null) {
                continue;
            }
            sb.append("\ncaseKey=").append(key);
            append(sb, "제목", c.title());
            append(sb, "소비자 주장", c.complaint());
            append(sb, "쟁점", c.issue());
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
        var options = root.putObject("properties").putObject("options").put("type", "array");
        var item = options.putObject("items").put("type", "object").put("additionalProperties", false);
        var p = item.putObject("properties");
        p.putObject("kind")
                .put("type", "string")
                .putArray("enum")
                .add("CONSUMER_BELIEF")
                .add("OTHER_TARGET");
        p.putObject("value").put("type", "string");
        p.putObject("critical").put("type", "boolean");
        item.putArray("required").add("kind").add("value").add("critical");
        root.putArray("required").add("options");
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
