package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.dispute.search.DocKind;
import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.document.application.analysis.SectionBlocks.Kind;
import com.sona.api.document.application.analysis.SectionRiderScoring.IssueType;
import com.sona.api.document.application.analysis.SectionScope.Decision;
import com.sona.api.document.application.analysis.SectionScope.Judged;
import com.sona.api.document.application.analysis.SectionScope.Reason;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** section 방식 2단계: 특약 구간·사례 모으기·쟁점 확인·예외 숫자·점수·13,000자 고르기 (이슈 #84) */
class SectionScoringTest {

    private static final String RIDER = String.join(
            "\n",
            "-. 무배당암수술특약A(L1)",
            "암수술비 수술 1회당 500만원 지급 표 " + "가".repeat(60),
            "주)",
            "1. 암보장개시일은 계약일부터 90일이 지난날의 다음 날로 합니다.",
            "2. 짧은 주석",
            "3. 갑상선암은 최초 1회에 한하여 지급하며 보험가입금액의 20%를 지급합니다 " + "나".repeat(60));

    @Test
    void 머리_줄과_번호_주석에서_나누고_80자_이하_조각은_앞에_붙인다() {
        var segments = SectionSegments.split(RIDER);

        assertThat(segments).hasSize(2);
        assertThat(segments.get(0)).startsWith("-. 무배당암수술특약A(L1)").contains("주)");
        // "1." 주석(80자 이하)·"2." 주석(80자 이하)은 앞 구간에 붙고, 긴 "3." 주석은 따로
        assertThat(segments.get(0)).contains("1. 암보장개시일은", "2. 짧은 주석");
        assertThat(segments.get(1)).startsWith("3. 갑상선암은");
    }

    @Test
    void 세_개_이상_특약에_똑같이_나오는_구간은_공통_문구다() {
        var shared = "1. 공통 주석 " + "다".repeat(90);
        var common = SectionSegments.common(List.of(
                List.of("특약A 머리 " + "a".repeat(90), shared),
                List.of("특약B 머리 " + "b".repeat(90), shared.replace(" ", "  ")),
                List.of("특약C 머리 " + "c".repeat(90), shared),
                List.of("특약D 머리 " + "d".repeat(90))));

        assertThat(common).containsExactly(SectionSegments.commonKey(shared));
    }

    @Test
    void 같은_주석이_특약마다_다른_번호로_붙어도_공통_문구로_본다() {
        String note = " 암보장개시일은 계약일부터 그 날을 포함하여 90일이 지난날의 다음 날로 합니다 " + "라".repeat(60);
        var common = SectionSegments.common(List.of(
                List.of("특약A 머리", "1." + note), List.of("특약B 머리", "2." + note), List.of("특약C 머리", "3." + note)));

        assertThat(common).containsExactly(SectionSegments.commonKey("1." + note));
        assertThat(SectionSegments.commonKey("12. 가 나")).isEqualTo("가나");
    }

    @Test
    void 구간_검색_결과를_사례별_최고점으로_합쳐_상위_15건을_고른다() {
        var first = new ArrayList<DisputeHit>();
        var second = new ArrayList<DisputeHit>();
        for (int i = 1; i <= 12; i++) {
            first.add(hit(i, "C" + i, 0.5 + i / 100.0));
            second.add(hit(i + 6, "C" + (i + 6), 0.4 + i / 100.0));
        }
        second.add(hit(1, "C1", 0.99)); // 같은 사례가 더 높은 점수로 다시 나옴

        var top = SectionRiderScoring.topCases(List.of(first, second));

        assertThat(top).hasSize(SectionRiderScoring.MAX_CASES);
        assertThat(top.getFirst().caseKey()).isEqualTo("C1");
        assertThat(top.getFirst().score()).isEqualTo(0.99);
        assertThat(top).extracting(DisputeHit::disputeCaseId).doesNotHaveDuplicates();
    }

    @Test
    void 예외_숫자는_문서_전체에서_1에서_3번만_나오는_숫자_단위다() {
        String document = RIDER + "\n다른 특약 500만원 500만원 500만원 90일 1회\n11회 지급";

        var numbers = SectionRiderScoring.exceptionNumbers(RIDER, SectionSegments.compact(document));

        // 500만원은 4번(제외), 90일 2번, 1회 2번("11회"는 다른 숫자), 20% 1번
        assertThat(numbers).containsExactlyInAnyOrder("90일", "1회", "20%");
    }

    @Test
    void GPT_쟁점_문구는_특약_글에_실제로_있을_때만_인정하고_점수를_낸다() {
        var usage = new ResponsesUsage();
        var calls = new AtomicInteger();
        var seenCases = new ConcurrentHashMap<String, Integer>();
        ResponsesClient fake = request -> {
            calls.incrementAndGet();
            String text = ((ResponsesClient.Text) request.content().getFirst()).text();
            seenCases.put("count", (int)
                    text.lines().filter(l -> l.startsWith("caseKey=")).count());
            return new Completed("""
                    {"issues":[
                      {"caseKey":"C1","issueType":"PERIOD","riderQuote":"계약일부터 90일이 지난날의 다음 날"},
                      {"caseKey":"C2","issueType":"LIMIT","riderQuote":"최초 1회에 한하여"},
                      {"caseKey":"C2","issueType":"LIMIT","riderQuote":"최초  1회에\\n한하여"},
                      {"caseKey":"C1","issueType":"EXCEPTION","riderQuote":"특약 글에 없는 문구입니다"},
                      {"caseKey":"C9","issueType":"COUNT","riderQuote":"수술 1회당"},
                      {"caseKey":"C1","issueType":"COUNT","riderQuote":"1회"}
                    ]}""");
        };
        var rider = new Block(Kind.RIDER, 2, "2. 보험금 지급사유", "-. 무배당암수술특약A(L1)", 3, 4, RIDER);
        var scoring = new SectionRiderScoring(
                fake, query -> List.of(hit(1, "C1", 0.9), hit(2, "C2", 0.8)), new ObjectMapper(), "m", null);

        var result = scoring.score(SectionRiderScoring.plan(List.of(rider)), RIDER, usage);

        var score = result.riders().getFirst();
        assertThat(calls).hasValue(1);
        assertThat(seenCases).containsEntry("count", 2);
        assertThat(result.searches()).isEqualTo(2); // 구간 2개 모두 검색
        assertThat(score.issues())
                .extracting(SectionRiderScoring.Issue::type)
                .containsExactly(IssueType.PERIOD, IssueType.LIMIT, IssueType.LIMIT);
        assertThat(score.rejected())
                .extracting(SectionRiderScoring.Rejected::reason)
                .containsExactly("QUOTE_NOT_IN_RIDER", "UNKNOWN_CASE", "QUOTE_TOO_SHORT");
        assertThat(score.distinctIssueTypes()).isEqualTo(2);
        // 문서 = 특약 글 하나: 500만원·90일·1회·20% 모두 1번씩 → 예외 숫자 4
        assertThat(score.exceptionNumbers()).hasSize(4);
        assertThat(score.score()).isEqualTo(2 * 2 + 4);
    }

    @Test
    void 알_수_없는_쟁점_열거값과_잘못된_형식은_유효한_쟁점과_별도로_기록한다() {
        var scoring = new SectionRiderScoring(request -> null, query -> List.of(), new ObjectMapper(), "m", null);
        var issues = new ArrayList<SectionRiderScoring.Issue>();
        var rejected = new ArrayList<SectionRiderScoring.Rejected>();
        var cases = List.of(hit(1, "C1", 0.9));
        String valid = "{\"caseKey\":\"C1\",\"issueType\":\"LIMIT\",\"riderQuote\":\"최초 1회에 한하여\"}";
        String wrongType = valid.replace("LIMIT", "UNKNOWN");
        String wrongQuote = valid.replace("\"최초 1회에 한하여\"", "1");
        assertThat(scoring.verify(
                        "{\"issues\":[" + wrongType + "," + wrongQuote + "]}", RIDER, cases, issues, rejected))
                .isEqualTo("INVALID_MODEL_RESPONSE");
        assertThat(issues).isEmpty();
        assertThat(rejected)
                .extracting(SectionRiderScoring.Rejected::reason)
                .containsExactly("UNKNOWN_ISSUE_TYPE", "INVALID_MODEL_RESPONSE");
        assertThat(scoring.verify(
                        "{\"issues\":[" + wrongType + "," + valid + "]}", RIDER, cases, issues, new ArrayList<>()))
                .isEqualTo("INVALID_MODEL_RESPONSE");
        assertThat(issues).extracting(SectionRiderScoring.Issue::type).containsExactly(IssueType.LIMIT);
    }

    @Test
    void 사례가_없거나_쟁점이_확인되지_않으면_0점이고_GPT를_부르지_않는다() {
        var calls = new AtomicInteger();
        ResponsesClient fake = request -> {
            calls.incrementAndGet();
            return new Completed("{\"issues\":[]}");
        };
        var rider = new Block(Kind.RIDER, 2, "2. 보험금 지급사유", "-. 무배당A특약", 3, 3, "-. 무배당A특약\n1회당");
        var scoring = new SectionRiderScoring(fake, query -> List.of(), new ObjectMapper(), "m", null);

        var score = scoring.score(SectionRiderScoring.plan(List.of(rider)), rider.text(), new ResponsesUsage())
                .riders()
                .getFirst();

        assertThat(calls).hasValue(0);
        assertThat(score.score()).isZero();
        assertThat(score.hasIssues()).isFalse();
    }

    @Test
    void GPT_입력은_사례마다_제목_소비자_주장_쟁점_판단_이유를_각_350자까지만_넣는다() {
        var hit = new DisputeHit(
                1,
                "C1",
                DocKind.DECISION,
                "제목",
                "u",
                0.9,
                1,
                "원문조각은넣지않음",
                null,
                "주".repeat(500),
                "쟁점",
                "판".repeat(2000),
                null);
        var rider = new Block(Kind.RIDER, 2, "2. 보험금 지급사유", "-. 무배당A특약", 3, 3, "-. 무배당A특약\n1회당");
        var scoring = new SectionRiderScoring(request -> null, query -> List.of(), new ObjectMapper(), "m", null);

        String input = scoring.input(rider, List.of(hit));

        assertThat(input).contains("caseKey=C1 | 종류=DECISION", "제목: 제목", "쟁점: 쟁점");
        assertThat(input).contains("소비자 주장: " + "주".repeat(350) + "\n").doesNotContain("주".repeat(351));
        assertThat(input).contains("판단 이유: " + "판".repeat(350)).doesNotContain("판".repeat(351));
        assertThat(input).doesNotContain("원문조각은넣지않음");
    }

    @Test
    void 예외_숫자를_셀_남은_글은_빼기_블록을_뺀_글이다() {
        var scope = new SectionScope.Result(List.of(
                new Judged(block(Kind.CHAPTER, "1. 특이사항", 1, 1), Decision.ALWAYS, Reason.ESSENTIAL),
                new Judged(
                        new Block(Kind.RIDER, 2, "2.", "-. 무배당A(L1)", 2, 2, "90일"),
                        Decision.CANDIDATE,
                        Reason.RIDER_CANDIDATE),
                new Judged(
                        new Block(Kind.RIDER, 2, "2.", "-. 무배당A(L2)", 3, 3, "90일"),
                        Decision.EXCLUDED,
                        Reason.L2_DUPLICATE)));

        assertThat(scope.remainingText()).isEqualTo("가\n90일");
    }

    @Test
    void 항상_넣기를_먼저_넣고_점수_순으로_한도까지_고르며_넘치는_특약은_건너뛴다() {
        var always = block(Kind.CHAPTER, "1. 상품의 특이사항", 1, 100);
        var big = block(Kind.RIDER, "-. 무배당큰특약", 2, 80);
        var small = block(Kind.RIDER, "-. 무배당작은특약", 3, 30);
        var tie = block(Kind.RIDER, "-. 무배당같은점수특약", 4, 30);
        var none = block(Kind.RIDER, "-. 무배당쟁점없는특약", 5, 1);
        var scope = new SectionScope.Result(List.of(
                new Judged(always, Decision.ALWAYS, Reason.ESSENTIAL),
                new Judged(big, Decision.CANDIDATE, Reason.RIDER_CANDIDATE),
                new Judged(small, Decision.CANDIDATE, Reason.RIDER_CANDIDATE),
                new Judged(tie, Decision.CANDIDATE, Reason.RIDER_CANDIDATE),
                new Judged(none, Decision.CANDIDATE, Reason.RIDER_CANDIDATE)));
        var scores = List.of(score(big, 9), score(small, 5), score(tie, 5), score(none, 0));

        var selected = SectionSelection.select(scope, scores, 165, Block::chars);

        // 100 + 큰특약 80 > 165 → 건너뜀, 작은특약 30, 같은점수특약 30 (문서 순서) → 160
        assertThat(selected.riders()).extracting(r -> r.block().title()).containsExactly("-. 무배당작은특약", "-. 무배당같은점수특약");
        assertThat(selected.total()).isEqualTo(160);
        assertThat(selected.ridersTotal()).isEqualTo(60);
    }

    private static Block block(Kind kind, String title, int page, int chars) {
        return new Block(kind, 2, "2. 보험금 지급사유", title, page, page, "가".repeat(chars));
    }

    private static SectionRiderScoring.RiderScore score(Block block, int score) {
        return new SectionRiderScoring.RiderScore(
                block, 1, 0, List.of(), List.of(), List.of(), List.of(), List.of(), score > 0 ? 1 : 0, score, null);
    }

    private static DisputeHit hit(long id, String key, double score) {
        return new DisputeHit(
                id,
                key,
                DocKind.CASE,
                "사례 " + key,
                "https://example.invalid/" + key,
                score,
                id,
                "원문",
                null,
                null,
                "쟁점",
                null,
                null);
    }
}
