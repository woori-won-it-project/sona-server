package com.sona.api.experiment.application;

import com.sona.api.document.application.TableText;
import com.sona.api.document.domain.Clause;
import com.sona.api.document.domain.Document;
import com.sona.api.experiment.api.ExperimentComparisonResponse;
import com.sona.api.experiment.api.ExperimentComparisonResponse.Rates;
import com.sona.api.experiment.api.ExperimentComparisonResponse.Result;
import com.sona.api.experiment.api.ExperimentComparisonResponse.Row;
import com.sona.api.experiment.api.ExperimentComparisonResponse.Version;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.persona.engine.SentenceAligner;
import com.sona.api.persona.engine.SentenceSplitter;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.revision.application.RevisionChecker;
import com.sona.api.revision.application.RevisionSuggestionService;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 13 실험 전후 비교 (수정 전 V_n → 수정 후 V_m). 같은 검수의 완료된 두 실험을 응답 분포와 문항별로 비교한다.
 *
 * <ul>
 *   <li>응답 분포: 정답 / 일반 오답 / 치명적 오답(실제보다 더 받는다고 믿는 보기) / 판단 불가. 비율은 전체 응답 대비 %
 *   <li>문항별: 수정 전 실험에서 수정 제안을 받은 문항만 비교한다 (이슈 #213). 두 문서를 줄 단위로 맞춰 근거 자리가
 *       실제로 바뀌었는지(revised)를 함께 내려 준다. 바뀐 곳을 못 찾은 문항도 빼지 않는다.
 *       결과는 오답률(일반 + 치명적 + 판단 불가) 수정 전 → 수정 후
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ExperimentComparisonService {

    static final String METRIC = "오답률";
    /** 수정 후 오답률이 이 값 이하로 내려가면 오해 해소로 본다 */
    static final double RESOLVED_RATE = 20.0;

    private final ReviewFinder reviewFinder;
    private final ExperimentRepository experiments;
    private final ExperimentResponseRepository responses;
    private final QuestionOptionRepository options;
    private final RevisionSuggestionRepository suggestions;
    private final GuideTextReader guideTextReader;

    public ExperimentComparisonResponse compare(
            Long memberId, Long reviewId, Long baselineExperimentId, Long targetExperimentId) {
        reviewFinder.getOwned(memberId, reviewId);
        if (baselineExperimentId == null
                || targetExperimentId == null
                || baselineExperimentId.equals(targetExperimentId)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        Experiment baseline = load(reviewId, baselineExperimentId);
        Experiment target = load(reviewId, targetExperimentId);
        if (baseline.getStatus() != ExperimentStatus.COMPLETED || target.getStatus() != ExperimentStatus.COMPLETED) {
            throw new BusinessException(ErrorCode.COMPARISON_NOT_AVAILABLE);
        }
        if (baseline.getRoundNumber() >= target.getRoundNumber()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        List<ExperimentResponse> before = responses.findByExperimentId(baseline.getId());
        List<ExperimentResponse> after = responses.findByExperimentId(target.getId());
        List<Question> questions = before.stream()
                .map(ExperimentResponse::getQuestion)
                .collect(Collectors.toMap(Question::getId, q -> q, (a, b) -> a))
                .values()
                .stream()
                .sorted(Comparator.comparing(Question::getId))
                .toList();
        List<Long> questionIds = questions.stream().map(Question::getId).toList();
        var questionOptions = options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(questionIds);
        Set<String> critical = questionOptions.stream()
                .filter(QuestionOption::isCritical)
                .map(o -> key(o.getQuestion().getId(), o.getOptionKey()))
                .collect(Collectors.toSet());
        Map<Long, String> correctAnswers = questionOptions.stream()
                .filter(QuestionOption::isCorrect)
                .collect(Collectors.toMap(o -> o.getQuestion().getId(), QuestionOption::getOptionText, (a, b) -> a));
        Map<Long, RevisionSuggestion> revisions = suggestions.findByExperimentId(baseline.getId()).stream()
                .collect(Collectors.toMap(s -> s.getQuestion().getId(), s -> s, (a, b) -> a));
        Set<Long> answeredAfter =
                after.stream().map(r -> r.getQuestion().getId()).collect(Collectors.toSet());

        Document originalGuide = guideTextReader.guideOf(baseline.getId()).orElse(null);
        Document revisedGuide = guideTextReader.guideOf(target.getId()).orElse(null);
        List<String> originalLines =
                originalGuide == null ? List.of() : SentenceSplitter.split(guideTextReader.textOf(originalGuide));
        List<String> revisedLines =
                revisedGuide == null ? List.of() : SentenceSplitter.split(guideTextReader.textOf(revisedGuide));
        // 수정 후 줄마다 수정 전 어느 줄을 고친 것인지 (재실험 읽기와 같은 맞춤). 새로 생긴 줄은 -1
        int[] origin = SentenceAligner.align(originalLines, revisedLines);
        List<Clause> originalClauses = originalGuide == null ? List.of() : guideTextReader.clausesOf(originalGuide);
        List<Integer> originalPages = TableNoteLinker.pagesOf(originalClauses, originalLines.size());
        List<Integer> revisedPages = revisedGuide == null
                ? null
                : TableNoteLinker.pagesOf(guideTextReader.clausesOf(revisedGuide), revisedLines.size());

        List<Match> matches = new ArrayList<>();
        for (int i = 0; i < questions.size(); i++) {
            Question question = questions.get(i);
            long id = question.getId();
            // 수정 전 실험에서 수정 제안을 받은 문항만 비교한다. 수정본에서 바뀐 곳을 못 찾아도 빼지 않고 revised=false 로 보인다 (이슈 #213)
            RevisionSuggestion revision = revisions.get(id);
            if (revision == null || !answeredAfter.contains(id)) {
                continue;
            }
            var original = originalSpan(originalLines, revision, question, correctAnswers.get(id));
            if (original != null) {
                original = sameCopy(
                        originalLines,
                        revisedLines,
                        origin,
                        original,
                        revision.getSourceLine(),
                        revision.getSourcePage(),
                        originalPages,
                        question.getQuestionText());
            }
            boolean changed = false;
            int[] range = original == null ? null : revisedRange(origin, original.start(), original.end());
            if (range != null) {
                changed = !body(originalLines.subList(original.start(), original.end() + 1))
                        .equals(body(revisedLines.subList(range[0], range[1] + 1)));
            }
            Integer page = revision.getSourcePage() != null || original == null
                    ? revision.getSourcePage()
                    : RevisionSuggestionService.pageOf(
                            originalClauses, originalLines, original.start(), original.text());
            matches.add(new Match(i, question, revision, original, range, changed, page));
        }
        List<List<Integer>> notes =
                linkNotes(matches, originalLines, revisedLines, origin, revisedPages, correctAnswers);

        List<Row> rows = new ArrayList<>();
        Set<Long> compared = new HashSet<>();
        for (int k = 0; k < matches.size(); k++) {
            Match m = matches.get(k);
            long id = m.question().getId();
            String beforeText =
                    m.original() != null ? m.original().text() : m.revision().getOriginalText();
            // 제안 전문이 아니라 업로드 문서에서 확인한 글만 내려 보낸다.
            Set<Integer> shown = new TreeSet<>(notes.get(k));
            if (m.range() != null) {
                for (int j = m.range()[0]; j <= m.range()[1]; j++) {
                    shown.add(j);
                }
            }
            String revisedText = shown.isEmpty()
                    ? null
                    : shown.stream().map(revisedLines::get).collect(Collectors.joining(" "));
            boolean changed = m.changed() || !notes.get(k).isEmpty();
            Double wrongBefore = wrongRate(before, id, critical);
            Double wrongAfter = wrongRate(after, id, critical);
            rows.add(new Row(
                    id,
                    m.number() + 1,
                    m.question().getQuestionText(),
                    m.page(),
                    "Q" + (m.number() + 1),
                    beforeText == null ? null : TableText.readable(beforeText),
                    revisedText == null ? null : TableText.readable(revisedText),
                    changed,
                    new Result(wrongBefore, wrongAfter, METRIC, label(wrongBefore, wrongAfter))));
            compared.add(id);
        }
        var comparedBefore = before.stream()
                .filter(r -> compared.contains(r.getQuestion().getId()))
                .toList();
        var comparedAfter = after.stream()
                .filter(r -> compared.contains(r.getQuestion().getId()))
                .toList();
        return new ExperimentComparisonResponse(
                reviewId,
                version(baseline, originalGuide, comparedBefore, critical),
                version(target, revisedGuide, comparedAfter, critical),
                rows);
    }

    /** 비교할 문항 하나의 근거 자리. number 는 문항 순서(0부터) */
    private record Match(
            int number,
            Question question,
            RevisionSuggestion revision,
            ReportCalculator.EvidenceSpan original,
            int[] range,
            boolean changed,
            Integer page) {}

    /**
     * 근거 바로 앞뒤에서 바뀐 곳을 못 찾은 문항에 표 아래 주) 블록을 잇는다 (이슈 #238). 바로 앞뒤에서 찾은 문항은 그대로 둔다. 한 블록에 여러 급부를
     * 묶어 쓰므로 블록은 여러 문항이 함께 쓸 수 있다.
     *
     * @return matches 순서대로 붙일 수정본 줄 번호
     */
    static List<List<Integer>> linkNotes(
            List<Match> matches,
            List<String> originalLines,
            List<String> revisedLines,
            int[] origin,
            List<Integer> revisedPages,
            Map<Long, String> correctAnswers) {
        List<Integer> open = new ArrayList<>();
        List<TableNoteLinker.Target> targets = new ArrayList<>();
        for (int k = 0; k < matches.size(); k++) {
            Match m = matches.get(k);
            if (m.range() != null && m.changed()) {
                continue;
            }
            open.add(k);
            targets.add(target(
                    m,
                    originalLines,
                    origin,
                    revisedPages,
                    correctAnswers.get(m.question().getId())));
        }
        List<List<Integer>> out = new ArrayList<>(Collections.nCopies(matches.size(), List.of()));
        if (targets.isEmpty()) {
            return out;
        }
        var linked = TableNoteLinker.link(revisedLines, origin, revisedPages, targets);
        for (int t = 0; t < open.size(); t++) {
            out.set(open.get(t), linked.get(t).lines());
        }
        return out;
    }

    private static TableNoteLinker.Target target(
            Match m, List<String> originalLines, int[] origin, List<Integer> revisedPages, String correctAnswer) {
        var original = m.original();
        // 수정본에서 근거 자리: 근거 줄이 남아 있으면 그 줄, 아니면 근거 뒤 첫 원래 줄
        int anchor = m.range() != null ? m.range()[0] : origin.length;
        for (int j = 0; m.range() == null && original != null && j < origin.length; j++) {
            if (origin[j] >= original.start()) {
                anchor = j;
                break;
            }
        }
        // 같은 쪽: 근거 줄이 수정본에 남아 있으면 수정본 쪽, 아니면 수정 전 쪽
        Integer revisedPage = m.range() == null ? null : TableNoteLinker.pageAt(revisedPages, m.range()[0]);
        String benefit = original != null
                ? RevisionSuggestionService.benefit(originalLines, original.start(), original.text())
                : RevisionSuggestionService.benefit(List.of(), -1, m.revision().getOriginalText());
        return new TableNoteLinker.Target(
                anchor,
                revisedPage != null ? revisedPage : m.page(),
                m.revision().getSuggestedText(),
                benefit,
                RevisionChecker.numbers(correctAnswer).keySet());
    }

    /**
     * 수정 전 문서에서 문항 근거 자리. 수정 제안이 있으면 제안이 가리킨 원문으로, 없거나 못 찾으면 문항의 핵심 문구로 찾는다.
     */
    private static ReportCalculator.EvidenceSpan originalSpan(
            List<String> lines, RevisionSuggestion revision, Question question, String correctAnswer) {
        if (revision != null && revision.getOriginalText() != null) {
            var span = ReportCalculator.evidenceSpan(
                    lines, List.of(revision.getOriginalText()), correctAnswer, question.getQuestionText());
            if (span != null) {
                return span;
            }
        }
        if (question.getKeyPhrases() == null) {
            return null;
        }
        return ReportCalculator.evidenceSpan(
                lines, question.getKeyPhrases().lines().toList(), correctAnswer, question.getQuestionText());
    }

    /**
     * 근거와 글자가 같은 자리가 수정 전 문서에 여러 곳이면, 이 제안이 가리킨 자리를 고른다 (이슈 #239). 상품요약서는 L1·L2 표처럼 같은 표 칸
     * 글("특약 보험가입금액의 20% (다만, …10%를 지급함)")이 여러 급부에 반복돼, 글로 찾으면 담당자가 주)를 붙인 곳이 아닌 복사본을 잡아 "바뀐 곳을
     * 찾지 못했어요"가 나왔다.
     *
     * <ul>
     *   <li>제안에 근거 문장 번호가 있으면 그 번호에 가장 가까운 자리
     *   <li>없으면(번호를 저장하기 전 제안) 먼저 제안에 저장된 쪽(source_page)의 자리로 좁힌다. 실손 "입원 … 80%"처럼 같은 칸이 4·6·8·10쪽에
     *       반복되면 다른 쪽 주)가 붙을 수 있었다 (이슈 #238)
     *   <li>그 안에서 수정본에서 글자가 바뀐 자리 중 급부명("■" 줄)이 문항과 가장 맞는 자리. 괄호·문장부호만 다른 것은 PDF 를 다시 읽으며 생긴
     *       차이라 바뀐 것으로 보지 않는다. 다른 급부 칸의 닫는 괄호만 달라져도 그 칸을 먼저 잡았다
     *   <li>그 쪽에 바뀐 자리가 없으면 그 쪽 첫 자리. 쪽이 없거나 그 쪽에 자리가 없으면 문서 전체에서 같은 규칙, 바뀐 곳이 없으면 그대로
     * </ul>
     *
     * @param pages 수정 전 줄마다 쪽 번호. 모르면 null
     */
    static ReportCalculator.EvidenceSpan sameCopy(
            List<String> lines,
            List<String> revisedLines,
            int[] origin,
            ReportCalculator.EvidenceSpan span,
            Integer sourceLine,
            Integer sourcePage,
            List<Integer> pages,
            String questionText) {
        List<int[]> copies = copies(lines, span.start(), span.end());
        if (copies.size() < 2) {
            return span;
        }
        int[] chosen = null;
        if (sourceLine != null && sourceLine >= 0 && sourceLine < lines.size()) {
            chosen = copies.stream()
                    .min(Comparator.comparingInt(c -> distance(c, sourceLine)))
                    .orElseThrow();
        } else {
            List<int[]> onPage = sourcePage == null
                    ? List.of()
                    : copies.stream()
                            .filter(c -> sourcePage.equals(TableNoteLinker.pageAt(pages, c[0])))
                            .toList();
            List<int[]> pool = onPage.isEmpty() ? copies : onPage;
            int best = -1;
            for (int[] copy : pool) {
                if (!edited(lines, revisedLines, origin, copy[0], copy[1])) {
                    continue;
                }
                int score = headingScore(lines, copy[0], questionText);
                if (score > best) {
                    best = score;
                    chosen = copy;
                }
            }
            if (chosen == null && !onPage.isEmpty()) {
                chosen = onPage.get(0);
            }
        }
        if (chosen == null || (chosen[0] == span.start() && chosen[1] == span.end())) {
            return span;
        }
        return new ReportCalculator.EvidenceSpan(
                chosen[0], chosen[1], String.join(" ", lines.subList(chosen[0], chosen[1] + 1)), span.aside());
    }

    /** [start, end] 줄과 공백 빼고 글자가 같은 자리들 {시작 줄, 끝 줄}. 줄 처음에서 시작해 줄 끝에서 끝나는 자리만 (자기 자신 포함) */
    static List<int[]> copies(List<String> lines, int start, int end) {
        List<String> compact =
                lines.stream().map(line -> line.replaceAll("(?U)\\s+", "")).toList();
        String target = String.join("", compact.subList(start, end + 1));
        List<int[]> out = new ArrayList<>();
        if (target.isEmpty()) {
            return out;
        }
        for (int s = 0; s < compact.size(); s++) {
            if (compact.get(s).isEmpty() || !target.startsWith(compact.get(s))) {
                continue;
            }
            StringBuilder joined = new StringBuilder();
            for (int e = s; e < compact.size() && joined.length() < target.length(); e++) {
                joined.append(compact.get(e));
                if (!target.startsWith(joined.toString())) {
                    break;
                }
                if (joined.length() == target.length()) {
                    out.add(new int[] {s, e});
                }
            }
        }
        return out;
    }

    private static int distance(int[] copy, int line) {
        return line < copy[0] ? copy[0] - line : Math.max(0, line - copy[1]);
    }

    /** 수정 전 [start, end] 줄의 글자(한글·영문·숫자)가 수정본에서 바뀌었나. 공백·괄호·문장부호만 다르면 안 바뀐 것 */
    private static boolean edited(List<String> before, List<String> after, int[] origin, int start, int end) {
        int[] range = revisedRange(origin, start, end);
        return range != null
                && !letters(before.subList(start, end + 1)).equals(letters(after.subList(range[0], range[1] + 1)));
    }

    private static String letters(List<String> lines) {
        return body(lines).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** 급부명("■" 줄)을 근거 위로 몇 줄까지 찾을지 (표 한 줄은 급부명·지급사유·지급금액 몇 줄이다) */
    private static final int HEADING_LOOKBACK = 8;

    /** 이 자리 바로 위(또는 이 줄)의 "■" 줄이 문항과 겹치는 글자 2개 묶음 수. "■" 줄이 없거나 문항이 없으면 0 */
    static int headingScore(List<String> lines, int start, String questionText) {
        if (questionText == null) {
            return 0;
        }
        Set<String> question = pairs(questionText);
        for (int i = start; i >= 0 && start - i <= HEADING_LOOKBACK; i--) {
            String line = lines.get(i).strip();
            if (line.startsWith("■")) {
                Set<String> heading = pairs(line);
                heading.retainAll(question);
                return heading.size();
            }
        }
        return 0;
    }

    private static Set<String> pairs(String text) {
        String t = text.replaceAll("(?U)\\s+", "");
        Set<String> out = new HashSet<>();
        for (int i = 0; i + 2 <= t.length(); i++) {
            out.add(t.substring(i, i + 2));
        }
        return out;
    }

    /** 근거 바로 앞뒤에 새로 들어온 줄을 각각 몇 줄까지 근거에 붙일지 (예: 표 아래 주), 경고 줄) */
    static final int MAX_INSERTED_LINES = 6;

    /**
     * 수정 전 [start, end] 줄이 수정 후 어디인지 {시작, 끝} (끝 포함). origin 은 수정 후 줄마다 수정 전 줄 번호(새 줄은 -1).
     *
     * <ul>
     *   <li>근거 줄을 그대로 두었거나 고친 줄을 모아 범위로 삼는다
     *   <li>그 범위 바로 앞뒤에 붙은 새 줄(표 아래 주), 경고 줄 등)도 {@value #MAX_INSERTED_LINES}줄까지 넣는다
     *   <li>근거 줄이 모두 지워졌으면, 앞뒤 원래 줄 사이에 새로 들어온 줄을 본다. 앞뒤 줄도 없거나(문서를 통째로 바꿈) 새 줄이 너무 많으면 null
     * </ul>
     */
    static int[] revisedRange(int[] origin, int start, int end) {
        int from = -1;
        int to = -1;
        int gapFrom = 0;
        int gapTo = origin.length - 1;
        boolean pastEnd = false;
        for (int j = 0; j < origin.length; j++) {
            int o = origin[j];
            if (o >= start && o <= end) {
                if (from < 0) {
                    from = j;
                }
                to = j;
            } else if (o >= 0 && o < start) {
                gapFrom = j + 1;
            } else if (o > end && !pastEnd) {
                gapTo = j - 1;
                pastEnd = true;
            }
        }
        if (from < 0) {
            // 근거 줄이 남지 않았다: 앞뒤 원래 줄이 그대로 있고 그 사이에 새로 들어온 줄이 근거 길이 정도일 때만 바꿔 쓴 것으로 본다.
            // 문서를 통째로 바꿨으면 어느 줄이 이 근거를 고친 것인지 알 수 없다
            if (gapFrom == 0 || !pastEnd || gapFrom > gapTo) {
                return null;
            }
            if (gapTo - gapFrom + 1 > (end - start + 1) + MAX_INSERTED_LINES) {
                return null;
            }
            return new int[] {gapFrom, gapTo};
        }
        for (int k = 0; k < MAX_INSERTED_LINES && from > 0 && origin[from - 1] < 0; k++) {
            from--;
        }
        for (int k = 0; k < MAX_INSERTED_LINES && to < origin.length - 1 && origin[to + 1] < 0; k++) {
            to++;
        }
        return new int[] {from, to};
    }

    /** 조항 제목만 있는 줄 ("[갱신]") */
    private static final java.util.regex.Pattern TITLE_LINE = java.util.regex.Pattern.compile("^\\s*\\[[^\\]]*]\\s*$");

    /** 바뀌었는지 볼 글: 공백과 조항 제목 줄을 뺀다. 제목만 달라진 것은 소비자가 읽는 내용이 바뀐 것이 아니다 */
    private static String body(List<String> lines) {
        return lines.stream()
                .filter(line -> !TITLE_LINE.matcher(line).matches())
                .map(line -> line.replaceAll("(?U)\\s+", ""))
                .collect(Collectors.joining());
    }

    private Experiment load(Long reviewId, Long experimentId) {
        return experiments
                .findById(experimentId)
                .filter(e -> e.getReview().getId().equals(reviewId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private Version version(
            Experiment experiment, Document guide, List<ExperimentResponse> rows, Set<String> critical) {
        int correct = 0;
        int incorrect = 0;
        int criticalCount = 0;
        int undetermined = 0;
        for (ExperimentResponse r : rows) {
            switch (grade(r, critical)) {
                case CORRECT -> correct++;
                case CRITICAL -> criticalCount++;
                case INCORRECT -> incorrect++;
                case UNDETERMINED -> undetermined++;
            }
        }
        int total = rows.size();
        Long documentVersion = guide == null ? null : guide.getVersion();
        return new Version(
                experiment.getId(),
                experiment.getRoundNumber(),
                documentVersion,
                total,
                correct,
                incorrect,
                criticalCount,
                undetermined,
                new Rates(percent(correct, total), percent(incorrect, total), percent(criticalCount, total)));
    }

    private static Double wrongRate(List<ExperimentResponse> rows, long questionId, Set<String> critical) {
        List<ExperimentResponse> mine =
                rows.stream().filter(r -> r.getQuestion().getId() == questionId).toList();
        if (mine.isEmpty()) {
            return null;
        }
        long wrong =
                mine.stream().filter(r -> grade(r, critical) != Grade.CORRECT).count();
        return percent((int) wrong, mine.size());
    }

    private static String label(Double before, Double after) {
        if (before == null || after == null) {
            return null;
        }
        if (after <= RESOLVED_RATE && after < before) {
            return "오해 해소";
        }
        if (after < before) {
            return "일부 남음";
        }
        return "개선 없음";
    }

    private enum Grade {
        CORRECT,
        INCORRECT,
        CRITICAL,
        UNDETERMINED
    }

    private static Grade grade(ExperimentResponse r, Set<String> critical) {
        if (r.getGradingResult() == GradingResult.CORRECT) {
            return Grade.CORRECT;
        }
        if (r.getGradingResult() == GradingResult.INCORRECT) {
            return r.getSelectedOption() != null
                            && critical.contains(key(r.getQuestion().getId(), r.getSelectedOption()))
                    ? Grade.CRITICAL
                    : Grade.INCORRECT;
        }
        return Grade.UNDETERMINED;
    }

    private static String key(Long questionId, String optionKey) {
        return questionId + ":" + optionKey;
    }

    private static double percent(int part, int total) {
        return total == 0 ? 0.0 : Math.round(1000.0 * part / total) / 10.0;
    }
}
