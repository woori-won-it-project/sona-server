package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Question;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.SegmentResult;
import com.sona.api.document.application.analysis.SectionQuestionReview.CaseInfo;
import com.sona.api.document.application.analysis.SectionQuestionReview.Drop;
import com.sona.api.document.application.analysis.SectionQuestionReview.Item;
import com.sona.api.document.application.analysis.SectionQuestionReview.Reviewed;
import com.sona.api.document.application.analysis.SectionScope.Decision;
import com.sona.api.document.application.analysis.SectionScope.Judged;
import com.sona.api.document.application.analysis.SectionText.Line;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.persona.ai.PersonaAi;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * section 방식 문서 분석 (이슈 #84 v2, #107). 상품요약서에서 읽을 범위를 고르고, 구간별로 질문을 만든 뒤 심사·찍기 검사로 최종 문항을 고른다.
 *
 * <p>단계마다 메서드 하나다. 단계 이름·시간·실패 처리(lease 되돌리기)는 {@link ReviewQuestionAnalysisService} 가 그대로 맡는다.
 *
 * <ol>
 *   <li>{@link #read}: 상품요약서 PDF 글 (PDF 순서, 위치 정렬 안 함)
 *   <li>{@link #select}: 블록 나누기·빼기 판정 → 특약 쟁점 판정(GPT) → 13,000자(공백 제외) 고르기
 *   <li>{@link #generate}: 구간별 판례 검색 + 질문 생성(GPT, 구간당 최대 3개)
 *   <li>{@link #review}: 코드 검사 → 합치기 → 품질 심사(GPT, 5항목) → 찍기 검사(페르소나, 80% 초과 탈락) → 최종 고르기(최대 10)
 * </ol>
 */
final class SectionQuestionPipeline {
    private static final Logger log = LoggerFactory.getLogger(SectionQuestionPipeline.class);
    /** 찍기 검사에서 회차마다 페르소나 카드와 보기 순서를 고르는 시드. 같은 문항이면 같은 결과가 나오게 고정한다 (v2 측정과 같은 값) */
    static final long GUESS_SEED = 20261202L;

    static final String NO_PERSONA_PANEL = "NO_PERSONA_PANEL";

    record Settings(
            String model,
            String issueReasoningEffort,
            String generationReasoningEffort,
            String reviewReasoningEffort,
            Set<String> commonNumbers,
            boolean rewriteEnabled,
            boolean numericOnly) {
        Settings {
            commonNumbers = Set.copyOf(commonNumbers);
        }

        /** 숫자형만 쓰기 꺼짐 (이슈 #131 이전 동작) */
        Settings(
                String model,
                String issueReasoningEffort,
                String generationReasoningEffort,
                String reviewReasoningEffort,
                Set<String> commonNumbers,
                boolean rewriteEnabled) {
            this(
                    model,
                    issueReasoningEffort,
                    generationReasoningEffort,
                    reviewReasoningEffort,
                    commonNumbers,
                    rewriteEnabled,
                    false);
        }

        Settings(
                String model,
                String issueReasoningEffort,
                String generationReasoningEffort,
                String reviewReasoningEffort,
                Set<String> commonNumbers) {
            this(model, issueReasoningEffort, generationReasoningEffort, reviewReasoningEffort, commonNumbers, false);
        }

        /** 콤마로 여러 개. 공백·빈 칸은 무시한다 (예: "90일") */
        static Set<String> commonNumbers(String setting) {
            if (setting == null) {
                return Set.of();
            }
            return Arrays.stream(setting.split(","))
                    .map(SectionSegments::compact)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toUnmodifiableSet());
        }
    }

    /**
     * 심사·찍기 검사를 통과한 문항(최종 고르기 전). cards 는 찍기 재검사(다시 쓰기)에 같은 패널을 쓰려고 함께 둔다.
     */
    record ReviewOutcome(
            List<Reviewed> reviewed, List<Drop> dropped, int generated, int passedJudge, List<String> cards) {
        int passedGuess() {
            return reviewed.size();
        }
    }

    record ScopeSelection(List<Block> blocks, boolean failed) {}

    /** 상품요약서 PDF → 쪽별 줄. 운영은 {@link #readPdf}, 테스트는 한글 글꼴 없이 줄을 바로 준다 */
    @FunctionalInterface
    interface GuideReader {
        List<Line> read(DocumentStorage storage, String guideKey, Runnable checkDeadline) throws IOException;
    }

    private final ResponsesClient client;
    private final DisputeSearchService search;
    private final PersonaAi persona;
    private final Supplier<List<String>> personaCards;
    private final ObjectMapper mapper;
    private final Settings settings;
    private final GuideReader reader;

    SectionQuestionPipeline(
            ResponsesClient client,
            DisputeSearchService search,
            PersonaAi persona,
            Supplier<List<String>> personaCards,
            ObjectMapper mapper,
            Settings settings) {
        this(client, search, persona, personaCards, mapper, settings, SectionQuestionPipeline::readPdf);
    }

    SectionQuestionPipeline(
            ResponsesClient client,
            DisputeSearchService search,
            PersonaAi persona,
            Supplier<List<String>> personaCards,
            ObjectMapper mapper,
            Settings settings,
            GuideReader reader) {
        this.client = client;
        this.search = search;
        this.persona = persona;
        this.personaCards = personaCards;
        this.mapper = mapper;
        this.settings = settings;
        this.reader = reader;
    }

    List<Line> read(DocumentStorage storage, String guideKey, Runnable checkDeadline) throws IOException {
        return reader.read(storage, guideKey, checkDeadline);
    }

    static List<Line> readPdf(DocumentStorage storage, String guideKey, Runnable checkDeadline) throws IOException {
        ResponsesClient.Pdf guide;
        try (var pdf = AnalysisPdf.open(storage, guideKey, checkDeadline)) {
            checkDeadline.run();
            guide = pdf.original("product-guide.pdf");
        }
        return SectionText.read(guide, checkDeadline);
    }

    ScopeSelection select(List<Line> lines, Duration requestTimeout, ResponsesUsage usage) {
        var scope = SectionScope.judge(SectionBlocks.split(lines));
        var candidates =
                scope.with(Decision.CANDIDATE).stream().map(Judged::block).toList();
        var scores = new SectionRiderScoring(
                        client, search, mapper, settings.model(), requestTimeout, settings.issueReasoningEffort())
                .score(SectionRiderScoring.plan(candidates), scope.remainingText(), usage);
        var selected =
                SectionSelection.select(scope, scores.riders(), SectionSelection.CHAR_BUDGET, SectionSelection.SIZE);
        var blocks = new ArrayList<>(selected.always());
        selected.riders().forEach(r -> blocks.add(r.block()));
        log.info(
                "Section scope: blocks={}, alwaysBlocks={}, candidates={}, selectedRiders={}, selectedChars={}, searchFailures={}",
                scope.blocks().size(),
                selected.always().size(),
                candidates.size(),
                selected.riders().size(),
                selected.total(),
                scores.searchFailures());
        boolean failed =
                scores.searchFailures() > 0 || scores.riders().stream().anyMatch(rider -> rider.error() != null);
        if (!SectionSelection.hasPayoutChapter(scope)) {
            // 장 구조를 못 찾았다 (형식이 다른 문서). 쪽 순서대로 한도까지 읽는다 (이슈 #124)
            var pages = SectionSelection.byPage(lines, SectionSelection.CHAR_BUDGET);
            log.info(
                    "Section scope fallback: pages={}, selectedChars={}",
                    pages.size(),
                    pages.stream().mapToInt(Block::chars).sum());
            return new ScopeSelection(pages, failed);
        }
        return new ScopeSelection(List.copyOf(blocks), failed);
    }

    SectionQuestionGeneration.Result generate(List<Block> selected, Duration requestTimeout, ResponsesUsage usage) {
        var plan = SectionQuestionGeneration.plan(selected, settings.commonNumbers());
        if (settings.numericOnly()) {
            // 숫자형만 쓸 때는 숫자 후보가 없는 구간(조건·예외 문장만 있는 구간)은 GPT 로 만들지 않는다 (이슈 #131)
            plan = new SectionQuestionGeneration.Plan(plan.segments().stream()
                    .map(s -> new SectionQuestionGeneration.Segment(
                            s.blockTitle(),
                            s.text(),
                            s.candidates().stream()
                                    .filter(SectionAnswerCandidates.Candidate::numeric)
                                    .toList()))
                    .toList());
        }
        var generated = new SectionQuestionGeneration(
                        client,
                        search,
                        mapper,
                        settings.model(),
                        requestTimeout,
                        settings.generationReasoningEffort(),
                        settings.numericOnly())
                .generate(plan, usage);
        long failedSegments =
                generated.segments().stream().filter(s -> s.error() != null).count();
        log.info(
                "Section generation: segments={}, gptSegments={}, questions={}, rejected={}, failedSegments={}, searchFailures={}",
                plan.segments().size(),
                plan.toGenerate().size(),
                generated.questions(),
                generated.rejected(),
                failedSegments,
                generated.searchFailures());
        return generated;
    }

    ReviewOutcome review(SectionQuestionGeneration.Result generated, Duration requestTimeout, ResponsesUsage usage) {
        var items = items(generated);
        var dropped = new ArrayList<Drop>();
        var code = SectionQuestionReview.codeChecks(items, settings.commonNumbers());
        dropped.addAll(code.dropped());
        if (settings.numericOnly()) {
            code = SectionQuestionReview.numericOnly(code.kept());
            dropped.addAll(code.dropped());
        }
        var merged = SectionQuestionReview.merge(code.kept());
        dropped.addAll(merged.dropped());
        if (merged.kept().isEmpty()) {
            return new ReviewOutcome(List.of(), dropped, items.size(), 0, List.of());
        }
        var scores = judge(requestTimeout).judge(merged.kept(), cases(generated)::get, usage, dropped);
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
        if (passed.isEmpty()) {
            return new ReviewOutcome(List.of(), dropped, items.size(), 0, List.of());
        }
        var cards = personaCards.get();
        if (cards.isEmpty()) {
            throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", NO_PERSONA_PANEL));
        }
        var guesses = SectionQuestionReview.guess(passed, persona, cards, GUESS_SEED);
        var reviewed = new ArrayList<Reviewed>();
        for (Item item : passed) {
            var g = guesses.get(item.id());
            if (g.rate() > SectionQuestionReview.MAX_GUESS_RATE) {
                dropped.add(new Drop(item.id(), "GUESS", "GUESSABLE"));
            } else {
                reviewed.add(new Reviewed(item, scores.get(item.id()), g));
            }
        }
        log.info(
                "Section review: generated={}, afterCode={}, afterMerge={}, afterJudge={}, afterGuess={}",
                items.size(),
                code.kept().size(),
                merged.kept().size(),
                passed.size(),
                reviewed.size());
        return new ReviewOutcome(List.copyOf(reviewed), dropped, items.size(), passed.size(), cards);
    }

    boolean rewriteEnabled() {
        return settings.rewriteEnabled();
    }

    /** 오답 다시 쓰기 ({@link SectionOptionRewrite}). 대상이 없으면 GPT 를 부르지 않는다 */
    SectionOptionRewrite.Outcome rewrite(
            SectionQuestionGeneration.Result generated,
            ReviewOutcome reviewed,
            Duration requestTimeout,
            ResponsesUsage usage) {
        var outcome = new SectionOptionRewrite(
                        client,
                        mapper,
                        settings.model(),
                        requestTimeout,
                        settings.reviewReasoningEffort(),
                        settings.commonNumbers())
                .rewrite(
                        reviewed.reviewed(),
                        cases(generated)::get,
                        persona,
                        reviewed.cards(),
                        judge(requestTimeout),
                        usage);
        log.info(
                "Section rewrite: targets={}, rewritten={}, rechecked={}, improved={}, adopted={}, notes={}",
                outcome.targets(),
                outcome.rewritten(),
                outcome.rechecked(),
                outcome.improved(),
                outcome.adopted(),
                outcome.notes());
        return outcome;
    }

    /** 유형별 문항 수 (NUMERIC·CONDITION·TARGET), 로그·측정용 */
    static Map<SectionQuestionGeneration.QuestionType, Long> types(List<Reviewed> chosen) {
        return chosen.stream()
                .collect(Collectors.groupingBy(
                        r -> r.item().question().type(), java.util.TreeMap::new, Collectors.counting()));
    }

    /** 최종 고르기 (최대 10, 하한 8보다 적으면 남은 것을 모두) */
    static List<Reviewed> choose(List<Reviewed> reviewed) {
        return SectionQuestionReview.select(reviewed);
    }

    private SectionQuestionReview.Judge judge(Duration requestTimeout) {
        return new SectionQuestionReview.Judge(
                client, mapper, settings.model(), requestTimeout, settings.reviewReasoningEffort());
    }

    /** 생성 결과의 문항에 1부터 번호를 붙인다. 대상(target)은 문항이 나온 블록 제목 (특약당 최대 개수 계산에 쓴다) */
    static List<Item> items(SectionQuestionGeneration.Result generated) {
        var items = new ArrayList<Item>();
        for (SegmentResult segment : generated.segments()) {
            for (Question q : segment.questions()) {
                items.add(new Item(items.size() + 1, segment.segment().blockTitle(), q));
            }
        }
        return List.copyOf(items);
    }

    /** 문항 번호 → 그 문항이 나온 구간에서 찾은 판례. 생성할 때 caseKeys 는 이 목록 안에서만 허용됐다 */
    static Map<Integer, List<DisputeHit>> casesByItem(SectionQuestionGeneration.Result generated) {
        var out = new HashMap<Integer, List<DisputeHit>>();
        int id = 0;
        for (SegmentResult segment : generated.segments()) {
            for (int i = 0; i < segment.questions().size(); i++) {
                out.put(++id, segment.cases());
            }
        }
        return out;
    }

    private static Map<String, CaseInfo> cases(SectionQuestionGeneration.Result generated) {
        var out = new HashMap<String, CaseInfo>();
        for (SegmentResult segment : generated.segments()) {
            for (DisputeHit hit : segment.cases()) {
                out.putIfAbsent(
                        hit.caseKey(),
                        new CaseInfo(
                                hit.caseKey(), hit.title(), hit.complaint(), hit.disputeIssue(), hit.decisionReason()));
            }
        }
        return out;
    }
}
