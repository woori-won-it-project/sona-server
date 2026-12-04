package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Option;
import com.sona.api.document.application.analysis.QuestionDraftOutput.SourceType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesUsage;
import com.sona.api.persona.ai.PersonaAi;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/** section 방식 단계 연결(이슈 #107): 고르기 → 생성 → 심사·찍기 → 저장 형식 변환. GPT·검색·페르소나는 가짜 */
class SectionPipelineTest {

    @Test
    void 고르기_생성_심사를_거친_문항을_pdf_방식과_같은_저장_형식으로_바꾼다() {
        var usage = new ResponsesUsage();
        var pipeline = pipeline(neverCorrect(), List.of("카드"));

        var selected =
                pipeline.select(AnalysisBenchTest.SECTION_LINES, null, usage).blocks();
        var generated = pipeline.generate(selected, null, usage);
        var reviewed = pipeline.review(generated, null, usage);
        var chosen = SectionQuestionPipeline.choose(reviewed.reviewed());
        var drafts = SectionDrafts.from(
                chosen, SectionQuestionPipeline.casesByItem(generated), AnalysisBenchTest.SECTION_LINES);

        assertThat(selected).extracting(SectionBlocks.Block::title).contains("-. 무배당암수술특약A(L1)");
        assertThat(reviewed.generated()).isEqualTo(1);
        assertThat(chosen).hasSize(1);
        assertThat(usage.snapshot().calls()).isEqualTo(3); // 쟁점 판정 1 + 생성 1 + 심사 1 (찍기는 페르소나 AI)
        assertThat(drafts).singleElement().satisfies(draft -> {
            assertThat(draft.sourceType()).isEqualTo(SourceType.CASE_BASED);
            assertThat(draft.text()).isEqualTo("모의 질문");
            assertThat(draft.options()).hasSize(3);
            assertThat(draft.options())
                    .filteredOn(Option::correct)
                    .singleElement()
                    .satisfies(o -> assertThat(o.value()).isEqualTo("1회"));
            assertThat(draft.options()).filteredOn(Option::critical).hasSize(1);
            assertThat(draft.termsEvidence()).isEmpty();
            assertThat(draft.productGuideEvidence()).singleElement().satisfies(q -> {
                assertThat(q.text()).contains("1회");
                assertThat(q.startPage()).isEqualTo(3); // 고른 특약(L1) 쪽
            });
            assertThat(draft.caseEvidence()).singleElement().satisfies(c -> {
                assertThat(c.caseKey()).isEqualTo("Cmock");
                assertThat(c.chunkId()).isEqualTo(1L);
                assertThat(c.quote()).isEqualTo("모의 근거"); // 조각 글 복사본
            });
        });
    }

    @Test
    void 찍기율이_80퍼센트를_넘으면_최종에서_빠진다() {
        var usage = new ResponsesUsage();
        var pipeline = pipeline(alwaysCorrect(), List.of("카드"));
        var generated = pipeline.generate(
                pipeline.select(AnalysisBenchTest.SECTION_LINES, null, usage).blocks(), null, usage);

        var reviewed = pipeline.review(generated, null, usage);

        assertThat(reviewed.reviewed()).isEmpty();
        assertThat(reviewed.dropped()).anySatisfy(d -> assertThat(d.reason()).isEqualTo("GUESSABLE"));
    }

    @Test
    void 찍기_검사_패널이_없으면_이유를_붙여_실패한다() {
        var usage = new ResponsesUsage();
        var pipeline = pipeline(neverCorrect(), List.of());
        var generated = pipeline.generate(
                pipeline.select(AnalysisBenchTest.SECTION_LINES, null, usage).blocks(), null, usage);

        assertThatThrownBy(() -> pipeline.review(generated, null, usage))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED);
                    assertThat(failure.getDetails()).containsEntry("reason", SectionQuestionPipeline.NO_PERSONA_PANEL);
                });
    }

    @Test
    void 근거_쪽을_못_찾는_문항은_저장하지_않는다() {
        var usage = new ResponsesUsage();
        var pipeline = pipeline(neverCorrect(), List.of("카드"));
        var generated = pipeline.generate(
                pipeline.select(AnalysisBenchTest.SECTION_LINES, null, usage).blocks(), null, usage);
        var reviewed = pipeline.review(generated, null, usage);

        var drafts = SectionDrafts.from(
                reviewed.reviewed(),
                SectionQuestionPipeline.casesByItem(generated),
                List.of(new SectionText.Line(1, "다른 문서")));

        assertThat(reviewed.reviewed()).hasSize(1);
        assertThat(drafts).isEmpty();
    }

    @Test
    void 공통_숫자_설정은_콤마로_나누고_공백을_무시한다() {
        assertThat(SectionQuestionPipeline.Settings.commonNumbers(" 90 일, ,1년")).isEqualTo(Set.of("90일", "1년"));
        assertThat(SectionQuestionPipeline.Settings.commonNumbers(null)).isEmpty();
    }

    static SectionQuestionPipeline pipeline(PersonaAi persona, List<String> cards) {
        return pipeline(SectionBench.mockServices().client(), persona, cards, false);
    }

    static SectionQuestionPipeline pipeline(ResponsesClient client, PersonaAi persona, boolean rewrite) {
        return pipeline(client, persona, List.of("카드"), rewrite);
    }

    static SectionQuestionPipeline pipeline(
            ResponsesClient client, PersonaAi persona, List<String> cards, boolean rewrite) {
        var services = SectionBench.mockServices();
        return new SectionQuestionPipeline(
                client,
                services.search(),
                persona,
                () -> cards,
                new ObjectMapper(),
                new SectionQuestionPipeline.Settings("mock", "", "", "", services.commonNumbers(), rewrite),
                (storage, key, deadline) -> AnalysisBenchTest.SECTION_LINES);
    }

    /** 어떤 보기와도 맞지 않는 답 → 찍기율 0% */
    static PersonaAi neverCorrect() {
        return answering(null);
    }

    /** 정답 보기 내용을 아는 페르소나 → 찍기율 100% */
    static PersonaAi alwaysCorrect() {
        return answering("1회");
    }

    private static PersonaAi answering(String correctText) {
        return persona(options -> correctText != null, correctText);
    }

    /** 한 번 답할 때마다 보기 글 목록으로 맞힐지 정하고, 맞히면 correctText 보기를 고른다 */
    static PersonaAi persona(Predicate<List<String>> answersCorrectly, String correctText) {
        return new PersonaAi() {
            @Override
            public List<PersonaAnswer> answer(String card, String memo, List<QuestionWithOptions> questions) {
                return questions.stream()
                        .map(q -> {
                            var texts =
                                    q.options().stream().map(OptionView::text).toList();
                            String choice = answersCorrectly.test(texts)
                                    ? q.options().stream()
                                            .filter(o -> o.text().equals(correctText))
                                            .map(OptionView::key)
                                            .findFirst()
                                            .orElse("Z")
                                    : "Z";
                            return new PersonaAnswer(q.questionId(), choice, "가짜");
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
        };
    }
}
