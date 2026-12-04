package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Option;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.OptionKind;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Question;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.QuestionType;
import com.sona.api.document.application.analysis.SectionQuestionReview.Difficulty;
import com.sona.api.document.application.analysis.SectionQuestionReview.Drop;
import com.sona.api.document.application.analysis.SectionQuestionReview.Guess;
import com.sona.api.document.application.analysis.SectionQuestionReview.Item;
import com.sona.api.document.application.analysis.SectionQuestionReview.Reviewed;
import com.sona.api.document.application.analysis.SectionQuestionReview.Score;
import com.sona.api.document.application.analysis.SectionQuestionReview.Scores;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.persona.ai.PersonaAi;
import com.sona.api.persona.ai.PersonaAi.PersonaAnswer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** section 방식 3-3: 코드 검사·합치기·심사 기준·찍기 검사·최종 고르기 (이슈 #84) */
class SectionReviewTest {

    @Test
    void 숫자형만_쓰기는_조건형과_대상형을_빼고_뺀_문항만_돌려준다() {
        // 이슈 #131: 문장 보기는 정답만 길고 구체적이라 읽지 않아도 고를 수 있었다 (검수 39 평균 98.8)
        var items = List.of(
                item(1, "A", QuestionType.NUMERIC, "180일", "180일 경과 이전", "180일", "90일", "365일"),
                item(2, "A", QuestionType.CONDITION, "감면 전 기준", "감면 전 의료비 기준", "감면 전 기준", "감면 후 기준", "기준 없음"),
                item(3, "B", QuestionType.TARGET, "전립선암", "전립선암을 제외", "전립선암", "갑상선암", "위암"));

        var stage = SectionQuestionReview.numericOnly(items);

        assertThat(stage.kept()).extracting(Item::id).containsExactly(1);
        assertThat(stage.dropped())
                .extracting(Drop::id, Drop::reason)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(2, SectionQuestionReview.NOT_NUMERIC),
                        org.assertj.core.groups.Tuple.tuple(3, SectionQuestionReview.NOT_NUMERIC));
    }

    @Test
    void 보기_길이가_2배를_넘거나_공통_숫자_보장개시일이면_코드_검사에서_탈락한다() {
        // item(번호, 대상, 유형, 정답, 근거 문구, 보기 A(정답), B, C)
        var items = List.of(
                item(1, "A", QuestionType.CONDITION, "갑상선암 제외", "갑상선암은 제외합니다", "갑상선암 제외", "갑상선암 포함", "모든 암 제외"),
                item(
                        2,
                        "A",
                        QuestionType.CONDITION,
                        "직접 치료 목적",
                        "직접 치료 목적",
                        "직접 치료 목적",
                        "후유증과 합병증 치료도 모두 포함되는 것으로 봄",
                        "부목적"),
                item(3, "A", QuestionType.NUMERIC, "90일", "계약일부터 90일이 지난날", "90일", "30일", "60일"),
                item(4, "A", QuestionType.CONDITION, "부활일부터", "부활한 경우 보장개시일은 부활일부터", "부활일부터", "계약일부터", "청약일부터"));

        var stage = SectionQuestionReview.codeChecks(items, Set.of("90일"));

        assertThat(stage.kept()).extracting(Item::id).containsExactly(1);
        assertThat(stage.dropped())
                .extracting(Drop::id, Drop::reason)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(2, "OPTION_LENGTH"),
                        org.assertj.core.groups.Tuple.tuple(3, "COMMON_TOPIC"),
                        org.assertj.core.groups.Tuple.tuple(4, "COMMON_TOPIC"));
    }

    @Test
    void 보장개시일이_기준_시점으로만_쓰인_문항은_남긴다() {
        // 실속플러스하나로암보험 (이슈 #121): 장해 납입면제·알릴 의무·사기 취소는 근거에 보장개시일이 나오지만 묻는 것은 다른 숫자다
        var items = List.of(
                item(1, "A", QuestionType.NUMERIC, "50%", "보장개시일 이후에 동일한 재해로 장해지급률을 더하여 50% 이상", "50%", "30%", "80%"),
                item(2, "A", QuestionType.NUMERIC, "2년", "보장개시일부터 보험금 지급사유가 발생하지 않고 2년이 지났을 때", "2년", "1년", "5년"),
                item(3, "A", QuestionType.NUMERIC, "5년", "보장개시일로부터 5년 이내에 계약을 취소할 수 있습니다", "5년", "2년", "3년"),
                item(
                        4,
                        "A",
                        QuestionType.NUMERIC,
                        "180일",
                        "계약일로부터 180일 경과 이전에 진단 시 10%, 90일 이후",
                        "180일",
                        "90일",
                        "365일"),
                item(5, "A", QuestionType.NUMERIC, "다음날", "90일이 지난날의 다음날을 보장개시일로 합니다", "다음날", "당일", "30일 뒤"),
                item(6, "A", QuestionType.CONDITION, "부활일부터", "보장개시일이 부활일부터 계산됩니다", "부활일부터", "계약일부터", "청약일부터"));

        var stage = SectionQuestionReview.codeChecks(items, Set.of("90일"));

        assertThat(stage.kept()).extracting(Item::id).containsExactly(1, 2, 3, 4);
        assertThat(stage.dropped())
                .extracting(Drop::id, Drop::reason)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(5, "COMMON_TOPIC"),
                        org.assertj.core.groups.Tuple.tuple(6, "COMMON_TOPIC"));
    }

    @Test
    void 정답_대상이_같고_근거가_겹치거나_질문_낱말이_절반_이상_같으면_앞_것만_남기고_정답_노출도_뺀다() {
        var first = item(1, "-. 암수술특약", QuestionType.NUMERIC, "1회", "수술 1회당 지급", "1회", "2회", "3회");
        var sameQuote = item(2, "-. 암수술특약", QuestionType.NUMERIC, "1회", "수술 1회당", "1회", "4회", "5회");
        var otherTarget = item(3, "-. 암치료특약", QuestionType.NUMERIC, "1회", "수술 1회당 지급", "1회", "2회", "3회");
        var leak = new Item(
                4,
                "-. 암치료특약",
                question(
                        QuestionType.CONDITION,
                        "갑상선암 제외 대상인데 기타피부암도 제외되나요?",
                        "기타피부암",
                        "기타피부암은 제외",
                        "기타피부암",
                        "갑상선암만",
                        "모든 암"));
        var leaked = new Item(
                5,
                "-. 암통원특약",
                question(
                        QuestionType.CONDITION,
                        "기타피부암 통원은 어떻게 되나요?",
                        "지급 안 됨",
                        "통원 지급 안 됨",
                        "지급 안 됨",
                        "지급 됨",
                        "절반 지급"));

        var stage = SectionQuestionReview.merge(List.of(first, sameQuote, otherTarget, leak, leaked));

        assertThat(stage.kept()).extracting(Item::id).containsExactly(1, 3, 4);
        assertThat(stage.dropped())
                .extracting(Drop::id, Drop::reason)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(2, "DUPLICATE"),
                        org.assertj.core.groups.Tuple.tuple(5, "ANSWER_LEAK"));
        assertThat(SectionQuestionReview.wordOverlap("암 수술 보험금 몇 회", "암 수술 보험금 언제"))
                .isEqualTo(0.75);
    }

    @Test
    void 명확성이나_근거_충분성이_2점_이하면_심사_탈락이다() {
        assertThat(SectionQuestionReview.scoreProblem(scores(2, 5, 5, 5, 5))).isEqualTo("LOW_CLARITY");
        assertThat(SectionQuestionReview.scoreProblem(scores(5, 2, 5, 5, 5))).isEqualTo("LOW_EVIDENCE");
        assertThat(SectionQuestionReview.scoreProblem(scores(3, 3, 1, 1, 1))).isNull();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "{\"score\":2}",
                "{\"score\":2,\"reason\":false}",
                "{\"score\":\"2\",\"reason\":\"x\"}",
                "{\"score\":2.7,\"reason\":\"x\"}",
                "{\"score\":9,\"reason\":\"x\"}",
                "{\"score\":4294967298,\"reason\":\"x\"}",
                "[]"
            })
    void 심사_응답이_형식에_맞지_않으면_JUDGE_FAILED_로_남긴다(String malformed) {
        ResponsesClient fake =
                request -> request.content().getFirst().toString().contains("문항2")
                        ? new Completed(judgeJson(4).replace("{\"score\":4,\"reason\":\"이유\"}", malformed))
                        : new Completed(judgeJson(4));
        var judge = new SectionQuestionReview.Judge(fake, new ObjectMapper(), "m", null, null);
        var dropped = new ArrayList<Drop>();
        var usage = new ResponsesUsage();

        var scores = judge.judge(
                List.of(
                        item(1, "A", QuestionType.NUMERIC, "1회", "문항1 1회", "1회", "2회", "3회"),
                        item(2, "A", QuestionType.NUMERIC, "2회", "문항2 2회", "2회", "3회", "4회")),
                key -> null,
                usage,
                dropped);

        assertThat(scores).containsOnlyKeys(1);
        assertThat(scores.get(1).total()).isEqualTo(20);
        assertThat(dropped).extracting(Drop::reason).containsExactly("JUDGE_FAILED");
    }

    @Test
    void 찍기_검사는_페르소나와_보기_순서를_바꿔_10회_묻고_찍기율과_난이도를_낸다() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        PersonaAi alwaysCorrect = new FakePersona(true, calls);
        var item = item(1, "A", QuestionType.NUMERIC, "1회", "1회", "1회", "2회", "3회");

        var guesses = SectionQuestionReview.guess(List.of(item), alwaysCorrect, List.of("카드1", "카드2"), 7L);
        var wrong = SectionQuestionReview.guess(List.of(item), new FakePersona(false, calls), List.of("카드"), 7L);

        assertThat(calls).hasValue(20); // 10회씩 두 번
        assertThat(guesses.get(1).rate()).isEqualTo(1.0);
        assertThat(guesses.get(1).difficulty()).isEqualTo(Difficulty.EASY);
        assertThat(wrong.get(1).rate()).isZero();
        assertThat(wrong.get(1).difficulty()).isEqualTo(Difficulty.HARD);
        assertThat(SectionQuestionReview.difficulty(0.35)).isEqualTo(Difficulty.HARD);
        assertThat(SectionQuestionReview.difficulty(0.5)).isEqualTo(Difficulty.MEDIUM);
        assertThat(SectionQuestionReview.difficulty(0.55)).isEqualTo(Difficulty.EASY);
    }

    @Test
    void 최종은_점수_순으로_난이도를_섞고_특약당_2개_숫자형_2개_이상_최대_10개다() {
        var list = new ArrayList<Reviewed>();
        int id = 0;
        // 같은 특약에 점수 높은 조건형 5개 (특약당 2개 제한에 걸림)
        for (int i = 0; i < 5; i++) {
            list.add(reviewed(++id, "-. 특약X", QuestionType.CONDITION, 25 - i, 0.2));
        }
        for (int i = 0; i < 12; i++) {
            Difficulty d = Difficulty.values()[i % 3];
            double rate = d == Difficulty.HARD ? 0.1 : d == Difficulty.MEDIUM ? 0.45 : 0.7;
            list.add(reviewed(++id, "-. 특약" + i, QuestionType.CONDITION, 20 - i, rate));
        }
        list.add(reviewed(++id, "-. 숫자특약1", QuestionType.NUMERIC, 6, 0.1));
        list.add(reviewed(++id, "-. 숫자특약2", QuestionType.NUMERIC, 5, 0.1));

        var chosen = SectionQuestionReview.select(list);

        assertThat(chosen).hasSize(10);
        assertThat(chosen.stream().filter(r -> r.item().target().equals("-. 특약X")))
                .hasSize(2);
        assertThat(chosen.stream().filter(r -> r.item().question().type() == QuestionType.NUMERIC))
                .hasSize(2);
        assertThat(chosen.stream().map(r -> r.guess().difficulty()).distinct()).hasSize(3);
    }

    @Test
    void 남은_문항이_8개보다_적으면_모두_고른다() {
        var list = List.of(
                reviewed(1, "-. A", QuestionType.NUMERIC, 20, 0.1),
                reviewed(2, "-. B", QuestionType.CONDITION, 18, 0.6));

        assertThat(SectionQuestionReview.select(list)).hasSize(2);

        // 특약 구분 없는 문서 (이슈 #124): 6개가 모두 같은 대상이어도 특약당 2개 제한 없이 모두
        var sameTarget = java.util.stream.IntStream.rangeClosed(1, 6)
                .mapToObj(i -> reviewed(i, "나. 보험금 지급사유", QuestionType.NUMERIC, 20 - i, 0.1 * i))
                .toList();
        assertThat(SectionQuestionReview.select(sameTarget)).hasSize(6);
    }

    @Test
    void 로컬_docker_DB_localhost_5432_만_허용하고_SSM_터널과_원격은_거부한다() {
        // SSM 터널: localhost 지만 운영(15432)·개발 RDS(15433). 그 밖의 포트도 거부
        for (String port : List.of("15432", "15433", "5433", "55432")) {
            var tunnel = new MockEnvironment()
                    .withProperty("POSTGRES_HOST", "localhost")
                    .withProperty("POSTGRES_PORT", port);
            assertThatThrownBy(() -> ReviewBench.LocalDb.requireLocal(tunnel))
                    .as(port)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("localhost:" + port);
        }
        var tunnelUrl = new MockEnvironment().withProperty("bench.db.url", "jdbc:postgresql://127.0.0.1:15432/sona");
        var remote =
                new MockEnvironment().withProperty("POSTGRES_HOST", "sona-prd.xxxx.ap-northeast-2.rds.amazonaws.com");
        var remoteUrl = new MockEnvironment().withProperty("bench.db.url", "jdbc:postgresql://10.0.0.5:5432/sona");
        var broken = new MockEnvironment().withProperty("bench.db.url", "postgres://localhost/sona");
        assertThatThrownBy(() -> ReviewBench.LocalDb.requireLocal(tunnelUrl)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ReviewBench.LocalDb.requireLocal(remote)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ReviewBench.LocalDb.requireLocal(remoteUrl)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ReviewBench.LocalDb.requireLocal(broken)).isInstanceOf(IllegalStateException.class);
        // 실제 연결 객체를 만드는 경로·로컬 DB 넣기 경로도 같은 검사를 거친다
        assertThatThrownBy(() -> ReviewBench.LocalDb.dataSource(tunnelUrl)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ReviewBench.LocalDbImport.run(
                        tunnelUrl,
                        "x",
                        java.util.Map.of(),
                        new java.io.PrintStream(new java.io.ByteArrayOutputStream())))
                .isInstanceOf(IllegalStateException.class);

        // 허용: 기본값(localhost:5432/sona), 127.0.0.1:5432
        assertThat(ReviewBench.LocalDb.requireLocal(new MockEnvironment()).toString())
                .isEqualTo("localhost:5432/sona");
        assertThat(ReviewBench.LocalDb.requireLocal(new MockEnvironment()
                                .withProperty("bench.db.url", "jdbc:postgresql://127.0.0.1:5432/sona"))
                        .toString())
                .isEqualTo("127.0.0.1:5432/sona");
    }

    private record FakePersona(boolean correct, java.util.concurrent.atomic.AtomicInteger calls) implements PersonaAi {
        @Override
        public List<PersonaAnswer> answer(String card, String memo, List<QuestionWithOptions> questions) {
            calls.incrementAndGet();
            assertThat(memo).isEqualTo(SectionQuestionReview.NO_MEMO);
            return questions.stream()
                    .map(q -> {
                        String key = q.options().stream()
                                .filter(o -> o.text().equals("1회") == correct)
                                .findFirst()
                                .orElseThrow()
                                .key();
                        return new PersonaAnswer(q.questionId(), key, "");
                    })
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
    }

    private static String judgeJson(int score) {
        var sb = new StringBuilder("{");
        for (String f : List.of("clarity", "evidence", "dispute", "importance", "noLeading")) {
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append('"').append(f).append("\":{\"score\":").append(score).append(",\"reason\":\"이유\"}");
        }
        return sb.append('}').toString();
    }

    private static Scores scores(int c, int e, int d, int i, int n) {
        return new Scores(new Score(c, ""), new Score(e, ""), new Score(d, ""), new Score(i, ""), new Score(n, ""));
    }

    private static Reviewed reviewed(int id, String target, QuestionType type, int total, double rate) {
        int each = total / 5;
        var s = scores(each, each, each, each, total - 4 * each);
        var q = item(id, target, type, id + "회", "근거 " + id + "회", id + "회", (id + 1) + "회", (id + 2) + "회");
        return new Reviewed(
                q, s, new Guess(10, (int) Math.round(rate * 10), rate, SectionQuestionReview.difficulty(rate)));
    }

    private static Item item(
            int id, String target, QuestionType type, String answer, String quote, String a, String b, String c) {
        return new Item(id, target, question(type, "질문 " + quote, answer, quote, a, b, c));
    }

    private static Question question(
            QuestionType type, String text, String answer, String quote, String a, String b, String c) {
        return new Question(
                type,
                text,
                answer,
                List.of(
                        new Option(a, OptionKind.ANSWER, true, false),
                        new Option(b, OptionKind.CONSUMER_BELIEF, false, true),
                        new Option(c, OptionKind.OTHER_TARGET, false, false)),
                "이유",
                quote,
                quote,
                List.of("C1"));
    }
}
