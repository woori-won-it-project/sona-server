package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.dispute.search.DocKind;
import com.sona.api.document.application.analysis.SectionAnswerCandidates.Candidate;
import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.document.application.analysis.SectionBlocks.Kind;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesUsage;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** section 방식 3-2: 구간 나누기·정답 후보 추출·구간별 생성과 코드 확인 (이슈 #84) */
class SectionGenerationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void 질문_생성_구간은_Q_네모_무배당_번호_주석에서_나누고_80자_이하는_앞에_붙인다() {
        String block = String.join(
                "\n",
                "1. 상품의 특이사항 및 보험가입자격요건",
                "가".repeat(90),
                "Q : 해약환급금 미지급형은 무엇인가요?",
                "나".repeat(90),
                "◼ 보험급부별 제한사유나 한도",
                "다".repeat(90),
                "1. 짧은 주석");

        var segments = SectionSegments.splitForGeneration(block);

        assertThat(segments).hasSize(3);
        assertThat(segments.get(1)).startsWith("Q : 해약환급금");
        assertThat(segments.get(2)).startsWith("◼ 보험급부별").endsWith("1. 짧은 주석");
    }

    @Test
    void 줄을_이어_붙이다_다로_끝나면_끊고_숫자가_있는_짧은_표_줄은_그_줄에서_끊는다() {
        var sentences = SectionAnswerCandidates.sentences(String.join(
                "\n",
                "피보험자가 이 특약의 보험기간 중 암으로 진단확정되고",
                "그 치료를 목적으로 수술을 받았을 때 지급합니다.",
                "최초 2회이후",
                "500만원 150만원",
                "갑상선암은 최초 1회에"));

        assertThat(sentences)
                .containsExactly(
                        "피보험자가 이 특약의 보험기간 중 암으로 진단확정되고 그 치료를 목적으로 수술을 받았을 때 지급합니다.",
                        "최초 2회이후",
                        "500만원 150만원",
                        "갑상선암은 최초 1회에");
    }

    @Test
    void 후보는_고른_글_안에서_1에서_3번만_나오는_숫자가_있는_문장이고_공통_숫자와_보험료_문장은_뺀다() {
        String segment = String.join(
                "\n",
                "최초 1년 미만 25%를 지급합니다.",
                "보장개시일은 계약일부터 90일이 지난날입니다.",
                "수술 1회당 150만원을 지급합니다.",
                "보험료는 월 30,000원입니다.",
                "해약환급금은 납입 중 50%입니다.");
        String selected = SectionSegments.compact(segment + "\n150만원 150만원 150만원");

        var candidates = SectionAnswerCandidates.extract(segment, selected, Set.of("90일"));

        // 25%·1년 은 1번, 1회 는 1번 → 후보. 150만원은 4번(제외: 문장 끝 마침표 바로 뒤 "…입니다.150만원" 도 센다),
        // 90일은 공통, 보험료·해약환급금 문장은 제외
        assertThat(candidates)
                .containsExactly(
                        new Candidate("최초 1년 미만 25%를 지급합니다.", List.of("1년", "25%")),
                        new Candidate("수술 1회당 150만원을 지급합니다.", List.of("1회")));
    }

    @Test
    void 숫자_반복은_소수점_뒤나_앞에_숫자가_붙은_경우는_다른_숫자로_세고_마침표_뒤는_같은_숫자로_센다() {
        String compact = SectionSegments.compact("2.5% 지급. 5% 지급합니다.5% 15%");

        assertThat(SectionAnswerCandidates.occurrences(compact, "5%")).isEqualTo(2);
    }

    @Test
    void 숫자_반복은_구간_안에서만_센다() {
        // 이슈 #128: 특약마다 반복되는 표 숫자(25%)도 그 구간 안에서 3번 이하면 후보다
        var always = new Block(Kind.CHAPTER, 1, "1.", "1.", 1, 1, "1년 미만 25%를 지급합니다.");
        var rider = new Block(Kind.RIDER, 2, "2.", "-. 무배당A특약", 2, 2, "-. 무배당A특약\n감액 25%를 지급합니다.");
        var other = new Block(Kind.RIDER, 2, "2.", "-. 무배당B특약", 3, 3, "-. 무배당B특약\n25%를 지급합니다. 25% 25% 25%");

        var plan = SectionQuestionGeneration.plan(List.of(always, rider, other), Set.of("90일"));

        assertThat(plan.segments()).hasSize(3);
        // 앞 두 구간은 25% 가 구간 안에서 1번 → 후보. 셋째 구간은 구간 안에서 4번 → 후보 아님
        assertThat(plan.toGenerate())
                .extracting(SectionQuestionGeneration.Segment::blockTitle)
                .containsExactly("1.", "-. 무배당A특약");
    }

    @Test
    void 숫자형만_쓰기면_GPT_지시문에_숫자형만_만들라고_붙인다() {
        // 이슈 #133: 붙이지 않으면 조건형·대상형만 만들어져 숫자형만 쓰기에서 모두 빠졌다
        var numeric = new SectionQuestionGeneration(request -> null, query -> List.of(), mapper, "m", null, null, true);
        var mixed = new SectionQuestionGeneration(request -> null, query -> List.of(), mapper, "m", null, null);

        assertThat(numeric.instructions()).endsWith(SectionQuestionGeneration.NUMERIC_ONLY_NOTE);
        assertThat(mixed.instructions()).doesNotContain("숫자형만");
    }

    @Test
    void 후보가_없는_구간은_검색도_GPT도_하지_않고_있는_구간만_만든다() {
        var searches = new AtomicInteger();
        var calls = new AtomicInteger();
        ResponsesClient fake = request -> {
            calls.incrementAndGet();
            return new Completed(question("1회", "수술 1회당", "C1"));
        };
        var withCandidate = new SectionQuestionGeneration.Segment(
                "-. 무배당A특약", "수술 1회당 지급합니다.", List.of(new Candidate("수술 1회당 지급합니다.", List.of("1회"))));
        var withoutCandidate = new SectionQuestionGeneration.Segment("-. 무배당A특약", "숫자 없는 글입니다.", List.of());
        var generation = new SectionQuestionGeneration(
                fake,
                query -> {
                    searches.incrementAndGet();
                    return List.of(hit("C1"));
                },
                mapper,
                "m",
                null,
                null);

        var usage = new ResponsesUsage();
        var result = generation.generate(
                new SectionQuestionGeneration.Plan(List.of(withoutCandidate, withCandidate)), usage);

        assertThat(searches).hasValue(1);
        assertThat(calls).hasValue(1);
        assertThat(result.segments()).hasSize(1);
        assertThat(result.questions()).isEqualTo(1);
        assertThat(result.segments().getFirst().questions().getFirst().answer()).isEqualTo("1회");
    }

    @Test
    void 규칙을_어긴_질문은_이유와_함께_버리고_구간당_3개까지만_남긴다() {
        var segment = new SectionQuestionGeneration.Segment(
                "-. 무배당A특약",
                "최초 1년 미만은 25%를 지급합니다.\n수술 1회당 지급합니다.",
                List.of(
                        new Candidate("최초 1년 미만은 25%를 지급합니다.", List.of("1년", "25%")),
                        new Candidate("수술 1회당 지급합니다.", List.of("1회"))));
        var generation = new SectionQuestionGeneration(request -> null, query -> List.of(), mapper, "m", null, null);
        String json = "{\"questions\":["
                + String.join(
                        ",",
                        item("25%", "25%", "50%", "%10", "최초 1년 미만은 25%", "C1", false), // 단위 다름
                        item("30%", "30%", "50%", "10%", "최초 1년 미만은 25%", "C1", false), // 후보 아님
                        item("25%", "25%", "50%", "10%", "최초 1년 미만은", "C1", false), // 근거 문구에 정답 없음
                        item("25%", "25%", "50%", "10%", "설명서에 없는 25%", "C1", false), // 근거 문구가 구간에 없음
                        item("25%", "25%", "50%", "10%", "최초 1년 미만은 25%", "C9", false), // 모르는 사례
                        item("25%", "25%", "50%", "10%", "최초 1년 미만은 25%", "C1", true), // 정답이 critical
                        item("25%", "25%", "50%", "10%", "최초 1년 미만은 25%", "C1", false),
                        item("1년", "1년", "2년", "3년", "최초 1년 미만", "C1", false),
                        item("1회", "1회", "2회", "3회", "수술 1회당", "C1", false),
                        item("1회", "1회", "4회", "5회", "수술 1회당", "C1", false)) // 4번째 → 구간 한도
                + "]}";
        var questions = new java.util.ArrayList<SectionQuestionGeneration.Question>();
        var rejected = new java.util.ArrayList<SectionQuestionGeneration.Rejected>();

        generation.verify(json, segment, List.of(hit("C1")), questions, rejected);

        assertThat(questions)
                .extracting(SectionQuestionGeneration.Question::answer)
                .containsExactly("25%", "1년", "1회");
        assertThat(rejected)
                .extracting(SectionQuestionGeneration.Rejected::reason)
                .containsExactly(
                        "UNIT_MISMATCH",
                        "ANSWER_NOT_CANDIDATE",
                        "QUOTE_WITHOUT_ANSWER",
                        "QUOTE_NOT_IN_SEGMENT",
                        "UNKNOWN_CASE",
                        "CORRECT_OPTION_CRITICAL",
                        "OVER_SEGMENT_LIMIT");
    }

    @Test
    void 지급제한_감액_예외_표현이_있는_문장은_조건_예외_후보다() {
        String segment = String.join(
                "\n",
                "피보험자가 고의로 자신을 해친 경우에는 보험금을 지급하지 않습니다.",
                "기타피부암, 갑상선암은 암의 정의에서 제외합니다.",
                "다만, 최초 1회에 한하여 지급합니다.",
                "보험료 납입이 면제된 경우에는 지급하지않습니다.",
                "수술을 받았을 때 지급합니다.");

        var candidates = SectionAnswerCandidates.extract(segment, SectionSegments.compact(segment), Set.of("90일"));

        assertThat(candidates)
                .extracting(Candidate::sentence, Candidate::markers)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("피보험자가 고의로 자신을 해친 경우에는 보험금을 지급하지 않습니다.", List.of("지급하지않")),
                        org.assertj.core.groups.Tuple.tuple("기타피부암, 갑상선암은 암의 정의에서 제외합니다.", List.of("제외")),
                        org.assertj.core.groups.Tuple.tuple("다만, 최초 1회에 한하여 지급합니다.", List.of("다만", "한하여")));
        // 셋째 문장은 숫자 후보도 된다 (1회가 1번)
        assertThat(candidates.get(2).numbers()).containsExactly("1회");
        assertThat(candidates.get(2).numeric()).isTrue();
        assertThat(candidates.get(0).numeric()).isFalse();
    }

    @Test
    void 조건_예외형과_대상형은_숫자_검사_없이_근거_문구가_구간에_있는지만_확인한다() {
        var segment = new SectionQuestionGeneration.Segment(
                "-. 무배당A특약",
                "피보험자가 고의로 자신을 해친 경우에는 보험금을 지급하지 않습니다.\n기타피부암, 갑상선암은 암의 정의에서 제외합니다.",
                List.of(new Candidate("피보험자가 고의로 자신을 해친 경우에는 보험금을 지급하지 않습니다.", List.of(), List.of("지급하지않"))));
        var noRule = new SectionQuestionGeneration.Segment(
                "-. 무배당B특약", "수술 1회당 지급합니다.", List.of(new Candidate("수술 1회당 지급합니다.", List.of("1회"))));
        var generation = new SectionQuestionGeneration(request -> null, query -> List.of(), mapper, "m", null, null);
        String json = "{\"questions\":["
                + String.join(
                        ",",
                        rule("CONDITION", "고의로 자신을 해친 경우", "고의로 자신을 해친 경우에는 보험금을 지급하지 않습니다"),
                        rule("TARGET", "기타피부암·갑상선암", "기타피부암, 갑상선암은 암의 정의에서 제외합니다"),
                        rule("CONDITION", "고의", "지급하지"), // 근거 문구가 짧음
                        rule("TARGET", "갑상선암", "설명서에 없는 문구입니다만 길게 적었습니다")) // 구간에 없음
                + "]}";
        var questions = new java.util.ArrayList<SectionQuestionGeneration.Question>();
        var rejected = new java.util.ArrayList<SectionQuestionGeneration.Rejected>();

        generation.verify(json, segment, List.of(hit("C1")), questions, rejected);
        var noRuleRejected = new java.util.ArrayList<SectionQuestionGeneration.Rejected>();
        generation.verify(
                "{\"questions\":[" + rule("CONDITION", "1회", "수술 1회당 지급합니다") + "]}",
                noRule,
                List.of(hit("C1")),
                new java.util.ArrayList<>(),
                noRuleRejected);

        assertThat(questions)
                .extracting(SectionQuestionGeneration.Question::type, SectionQuestionGeneration.Question::answer)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                SectionQuestionGeneration.QuestionType.CONDITION, "고의로 자신을 해친 경우"),
                        org.assertj.core.groups.Tuple.tuple(
                                SectionQuestionGeneration.QuestionType.TARGET, "기타피부암·갑상선암"));
        assertThat(rejected)
                .extracting(SectionQuestionGeneration.Rejected::reason)
                .containsExactly("QUOTE_TOO_SHORT", "QUOTE_NOT_IN_SEGMENT");
        assertThat(noRuleRejected)
                .extracting(SectionQuestionGeneration.Rejected::reason)
                .containsExactly("NO_RULE_CANDIDATE");
    }

    @Test
    void 잘못된_문항_형식이나_열거값은_유효한_형제_문항과_별도로_기록한다() {
        var segment = new SectionQuestionGeneration.Segment(
                "특약", "수술 1회당 지급", List.of(new Candidate("수술 1회당 지급", List.of("1회"))));
        var generation = new SectionQuestionGeneration(request -> null, query -> List.of(), mapper, "m", null, null);
        String valid = item("1회", "1회", "2회", "3회", "수술 1회당", "C1", false);
        var questions = new java.util.ArrayList<SectionQuestionGeneration.Question>();
        var rejected = new java.util.ArrayList<SectionQuestionGeneration.Rejected>();
        for (String invalid : List.of(
                valid.replace("NUMERIC", "UNRECOGNIZED"),
                valid.replace("OTHER_TARGET", "UNRECOGNIZED"),
                valid.replace("\"answerReason\":\"이유\",", ""),
                valid.replace("\"evidenceSentence\":\"문장\"", "\"evidenceSentence\":true"))) {
            questions.clear();
            rejected.clear();
            assertThat(generation.verify(
                            "{\"questions\":[" + invalid + "]}", segment, List.of(hit("C1")), questions, rejected))
                    .isEqualTo("INVALID_MODEL_RESPONSE");
            assertThat(questions).isEmpty();
            assertThat(rejected)
                    .extracting(SectionQuestionGeneration.Rejected::reason)
                    .containsExactly("INVALID_MODEL_RESPONSE");
            questions.clear();
            rejected.clear();
            assertThat(generation.verify(
                            "{\"questions\":[" + invalid + "," + valid + "]}",
                            segment,
                            List.of(hit("C1")),
                            questions,
                            rejected))
                    .isEqualTo("INVALID_MODEL_RESPONSE");
            assertThat(questions).hasSize(1);
        }
    }

    private static String rule(String type, String answer, String quote) {
        return "{\"type\":\"" + type + "\",\"questionText\":\"질문\",\"answer\":\"" + answer + "\",\"options\":["
                + "{\"value\":\"" + answer + "\",\"kind\":\"ANSWER\",\"correct\":true,\"critical\":false},"
                + "{\"value\":\"소비자가 믿은 쪽\",\"kind\":\"CONSUMER_BELIEF\",\"correct\":false,\"critical\":true},"
                + "{\"value\":\"다른 대상\",\"kind\":\"OTHER_TARGET\",\"correct\":false,\"critical\":false}],"
                + "\"answerReason\":\"이유\",\"evidenceSentence\":\"문장\",\"evidenceQuote\":\"" + quote + "\","
                + "\"caseKeys\":[\"C1\"]}";
    }

    private static String item(
            String answer,
            String correct,
            String belief,
            String other,
            String quote,
            String caseKey,
            boolean critical) {
        return "{\"type\":\"NUMERIC\",\"questionText\":\"질문\",\"answer\":\"" + answer + "\",\"options\":["
                + "{\"value\":\"" + correct + "\",\"kind\":\"ANSWER\",\"correct\":true,\"critical\":" + critical + "},"
                + "{\"value\":\"" + belief + "\",\"kind\":\"CONSUMER_BELIEF\",\"correct\":false,\"critical\":true},"
                + "{\"value\":\"" + other + "\",\"kind\":\"OTHER_TARGET\",\"correct\":false,\"critical\":false}],"
                + "\"answerReason\":\"이유\",\"evidenceSentence\":\"문장\",\"evidenceQuote\":\"" + quote + "\","
                + "\"caseKeys\":[\"" + caseKey + "\"]}";
    }

    private static String question(String answer, String quote, String caseKey) {
        return "{\"questions\":[" + item(answer, answer, "2회", "3회", quote, caseKey, false) + "]}";
    }

    private static DisputeHit hit(String key) {
        return new DisputeHit(1, key, DocKind.CASE, "제목", "u", 0.9, 1, "원문", null, "주장", "쟁점", "판단", null);
    }
}
