package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Option;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.OptionKind;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.Question;
import com.sona.api.document.application.analysis.SectionQuestionGeneration.QuestionType;
import com.sona.api.document.application.analysis.SectionQuestionReview.Drop;
import com.sona.api.document.application.analysis.SectionQuestionReview.Guess;
import com.sona.api.document.application.analysis.SectionQuestionReview.Item;
import com.sona.api.document.application.analysis.SectionQuestionReview.Reviewed;
import com.sona.api.document.application.analysis.SectionQuestionReview.Score;
import com.sona.api.document.application.analysis.SectionQuestionReview.Scores;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.persona.ai.PersonaAi;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 오답 다시 쓰기 (이슈 #107): 대상 고르기, 코드 확인, 찍기 재검사, 품질 재심사 되돌리기 */
class SectionOptionRewriteTest {

    @Test
    void 대상은_찍기율_40퍼센트_초과_80퍼센트_이하이고_높은_순으로_최대_8문항() {
        var reviewed = new java.util.ArrayList<Reviewed>();
        reviewed.add(reviewed(1, 0.4, 20)); // 40% 는 대상 아님
        reviewed.add(reviewed(2, 0.8, 20)); // 80% 는 대상
        reviewed.add(reviewed(3, 0.5, 18));
        reviewed.add(reviewed(4, 0.5, 22)); // 같은 찍기율이면 심사 합계 높은 쪽 먼저
        for (int id = 5; id <= 12; id++) {
            reviewed.add(reviewed(id, 0.6, 20));
        }

        var targets = SectionOptionRewrite.targets(reviewed);

        assertThat(targets).hasSize(SectionOptionRewrite.MAX_QUESTIONS);
        assertThat(targets).extracting(r -> r.item().id()).startsWith(2, 5, 6).doesNotContain(1, 3);
        assertThat(SectionOptionRewrite.targets(List.of(reviewed(3, 0.5, 18), reviewed(4, 0.5, 22))))
                .extracting(r -> r.item().id())
                .containsExactly(4, 3);
    }

    @Test
    void 찍기율이_낮아지고_재심사를_통과하면_오답만_바꾼_문항을_채택한다() {
        var usage = new ResponsesUsage();
        var pipeline = SectionPipelineTest.pipeline(SectionBench.mockServices().client(), halfUntilRewritten(), true);
        var generated = pipeline.generate(
                pipeline.select(AnalysisBenchTest.SECTION_LINES, null, usage).blocks(), null, usage);
        var reviewed = pipeline.review(generated, null, usage);
        long before = usage.snapshot().calls();

        var outcome = pipeline.rewrite(generated, reviewed, null, usage);

        assertThat(reviewed.reviewed())
                .singleElement()
                .satisfies(r -> assertThat(r.guess().rate()).isEqualTo(0.5));
        assertThat(outcome.targets()).isEqualTo(1);
        assertThat(outcome.adopted()).isEqualTo(1);
        assertThat(usage.snapshot().calls() - before).isEqualTo(2); // 다시 쓰기 1 + 품질 재심사 1 (찍기는 페르소나 AI)
        var question = outcome.reviewed().getFirst().item().question();
        assertThat(question.options()).extracting(Option::value).containsExactly("1회", "6회", "8회");
        assertThat(question.questionText()).isEqualTo("모의 질문");
        assertThat(question.answer()).isEqualTo("1회");
        assertThat(outcome.reviewed().getFirst().guess().rate()).isZero();
        assertThat(outcome.notes()).extracting(Drop::reason).containsExactly("ADOPTED");
    }

    @Test
    void 품질_재심사에서_명확성이_2점_이하면_원래_문항으로_되돌린다() {
        var usage = new ResponsesUsage();
        ResponsesClient mock = SectionBench.mockServices().client();
        ResponsesClient lowClarityAfterRewrite = request -> {
            String text = ((ResponsesClient.Text) request.content().getFirst()).text();
            if (request.schemaName().equals(SectionQuestionReview.SCHEMA_NAME) && text.contains("6회")) {
                return new ResponsesClient.Completed(scores(2, 4));
            }
            return mock.respond(request);
        };
        var pipeline = SectionPipelineTest.pipeline(lowClarityAfterRewrite, halfUntilRewritten(), true);
        var generated = pipeline.generate(
                pipeline.select(AnalysisBenchTest.SECTION_LINES, null, usage).blocks(), null, usage);
        var reviewed = pipeline.review(generated, null, usage);

        var outcome = pipeline.rewrite(generated, reviewed, null, usage);

        assertThat(outcome.improved()).isEqualTo(1);
        assertThat(outcome.adopted()).isZero();
        assertThat(outcome.reviewed()).isEqualTo(reviewed.reviewed());
        assertThat(outcome.notes()).extracting(Drop::reason).containsExactly("REJUDGE_LOW_CLARITY");
    }

    @Test
    void 찍기율이_낮아지지_않으면_재심사_없이_원래_문항을_둔다() {
        var usage = new ResponsesUsage();
        var pipeline = SectionPipelineTest.pipeline(SectionBench.mockServices().client(), halfThenAlways(), true);
        var generated = pipeline.generate(
                pipeline.select(AnalysisBenchTest.SECTION_LINES, null, usage).blocks(), null, usage);
        var reviewed = pipeline.review(generated, null, usage);
        long before = usage.snapshot().calls();

        var outcome = pipeline.rewrite(generated, reviewed, null, usage);

        assertThat(outcome.adopted()).isZero();
        assertThat(outcome.reviewed()).isEqualTo(reviewed.reviewed());
        assertThat(outcome.notes()).extracting(Drop::reason).containsExactly("NOT_IMPROVED");
        assertThat(usage.snapshot().calls() - before).isEqualTo(1); // 다시 쓰기만, 재심사 없음
    }

    @Test
    void 대상이_없으면_GPT_를_부르지_않는다() {
        var usage = new ResponsesUsage();
        var pipeline = SectionPipelineTest.pipeline(
                SectionBench.mockServices().client(), SectionPipelineTest.neverCorrect(), true);
        var generated = pipeline.generate(
                pipeline.select(AnalysisBenchTest.SECTION_LINES, null, usage).blocks(), null, usage);
        var reviewed = pipeline.review(generated, null, usage);
        long before = usage.snapshot().calls();

        var outcome = pipeline.rewrite(generated, reviewed, null, usage);

        assertThat(outcome.targets()).isZero();
        assertThat(usage.snapshot().calls()).isEqualTo(before);
    }

    @Test
    void 코드_확인은_그대로거나_정답과_같거나_길이가_어긋난_오답을_거른다() {
        var rewrite = new SectionOptionRewrite(null, new ObjectMapper(), "mock", null, "", Set.of("90일"));
        var before = question("1회", "2회", "3회");

        assertThat(rewrite.problem(before, question("1회", "3회", "2회"))).isEqualTo("UNCHANGED");
        assertThat(rewrite.problem(before, question("1회", "1회", "5회"))).isEqualTo("WRONG_EQUALS_ANSWER");
        assertThat(rewrite.problem(before, question("1회", "5회", "5회"))).isEqualTo("SAME_WRONG_OPTIONS");
        assertThat(rewrite.problem(before, question("1회", "5회", "연 1회를 넘는 횟수"))).isEqualTo("CODE_OPTION_LENGTH");
        assertThat(rewrite.problem(before, question("1회", "5회", "7회"))).isNull();
    }

    /** 원래 오답("2회")이 보이면 10회 중 5회 맞히고, 다시 쓴 뒤에는 늘 틀린다 */
    private static PersonaAi halfUntilRewritten() {
        var calls = new AtomicInteger();
        return SectionPipelineTest.persona(options -> options.contains("2회") && calls.incrementAndGet() % 2 == 0, "1회");
    }

    /** 원래 오답이 보이면 5회, 다시 쓴 뒤에는 늘 맞힌다 */
    private static PersonaAi halfThenAlways() {
        var calls = new AtomicInteger();
        return SectionPipelineTest.persona(
                options -> !options.contains("2회") || calls.incrementAndGet() % 2 == 0, "1회");
    }

    private static String scores(int clarity, int others) {
        var sb = new StringBuilder("{");
        for (String f : List.of("clarity", "evidence", "dispute", "importance", "noLeading")) {
            sb.append(sb.length() > 1 ? "," : "")
                    .append('"')
                    .append(f)
                    .append("\":{\"score\":")
                    .append(f.equals("clarity") ? clarity : others)
                    .append(",\"reason\":\"모의\"}");
        }
        return sb.append('}').toString();
    }

    private static Reviewed reviewed(int id, double rate, int total) {
        int each = total / 5;
        var s = new Score(each, "");
        var last = new Score(total - each * 4, "");
        return new Reviewed(
                new Item(id, "특약" + id, question("1회", "2회", "3회")),
                new Scores(s, s, s, s, last),
                new Guess(10, (int) Math.round(rate * 10), rate, SectionQuestionReview.difficulty(rate)));
    }

    private static Question question(String answer, String belief, String other) {
        return new Question(
                QuestionType.NUMERIC,
                "몇 회 지급하나요?",
                answer,
                List.of(
                        new Option(answer, OptionKind.ANSWER, true, false),
                        new Option(belief, OptionKind.CONSUMER_BELIEF, false, true),
                        new Option(other, OptionKind.OTHER_TARGET, false, false)),
                "근거",
                "연 1회 지급",
                "1회",
                List.of("Cmock"));
    }
}
