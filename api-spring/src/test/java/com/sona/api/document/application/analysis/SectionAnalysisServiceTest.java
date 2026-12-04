package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.member.domain.MemberRepository;
import com.sona.api.persona.ai.PersonaAi;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStep;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/** section 방식이 #95 분석 흐름(접수·lease·저장·실패 복구)을 pdf 방식과 똑같이 타는지 (이슈 #107) */
@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:h2:mem:sona-section-analysis;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")
@ActiveProfiles("mock")
class SectionAnalysisServiceTest {
    @Autowired
    private ReviewRepository reviews;

    @Autowired
    private DocumentRepository documents;

    @Autowired
    private MemberRepository members;

    @Autowired
    private QuestionRepository questions;

    @Autowired
    private QuestionEvidenceRepository evidences;

    @Autowired
    private QuestionOptionRepository options;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    private final DocumentStorage storage = mock(DocumentStorage.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void section_방식은_약관_분석_없이_문항을_만들어_기존_형식으로_저장하고_질문_고르기로_넘어간다() {
        long id = reviewWithDocuments();
        var terms = mock(ResponsesClient.class);

        var result = service(
                        SectionBench.mockServices().client(), terms, SectionPipelineTest.neverCorrect(), List.of("카드"))
                .analyze(1L, id);

        assertThat(result.productAnalysis()).isNull();
        assertThat(result.questions()).singleElement().satisfies(q -> {
            assertThat(q.options())
                    .extracting(ReviewQuestionAnalysisService.CreatedOption::optionKey)
                    .containsExactly("A", "B", "C");
            assertThat(q.options())
                    .filteredOn(ReviewQuestionAnalysisService.CreatedOption::correct)
                    .hasSize(1);
        });
        var saved = questions.findByReviewIdOrderByIdAsc(id);
        assertThat(saved).singleElement().satisfies(q -> {
            assertThat(q.getGenerationReason()).isEqualTo("모의");
            assertThat(q.getKeyPhrases()).contains("1회");
        });
        var savedEvidence =
                evidences.findByQuestionIdIn(List.of(saved.getFirst().getId()));
        assertThat(savedEvidence)
                .anySatisfy(e -> {
                    assertThat(e.getEvidenceText()).startsWith("[상품설명서 근거]");
                    assertThat(e.getSourcePage()).isEqualTo(3);
                })
                .anySatisfy(e -> {
                    assertThat(e.getCaseChunkId()).isEqualTo(1L);
                    assertThat(e.getEvidenceText()).isEqualTo("모의 근거");
                });
        assertThat(step(id)).isEqualTo(ReviewStep.QUESTION_SELECT);
        verifyNoInteractions(terms);
        assertThat(registry.get(AnalysisStageMetrics.NAME)
                        .tags("pipeline", "section", "stage", "SECTION_SCOPE", "outcome", "success")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 정상적으로_후보가_없거나_모두_탈락하면_작업을_완료한다(boolean blank) {
        long id = reviewWithDocuments();
        var base = SectionBench.mockServices().client();
        ResponsesClient client = request -> blank && SectionQuestionGeneration.SCHEMA_NAME.equals(request.schemaName())
                ? new ResponsesClient.Completed("{\"questions\":[]}")
                : base.respond(request);
        var workflow = service(
                client,
                mock(ResponsesClient.class),
                SectionPipelineTest.alwaysCorrect(),
                List.of("카드"),
                new ReviewAnalysisJobs(jdbc));
        workflow.submit(1L, id);
        var jobId = jdbc.queryForObject("SELECT id FROM review_analysis_jobs WHERE review_id = ?", UUID.class, id);
        workflow.runQueued(jobId);

        assertThat(jdbc.queryForObject("SELECT state FROM review_analysis_jobs WHERE id = ?", String.class, jobId))
                .isEqualTo("SUCCEEDED");
        assertThat(step(id)).isEqualTo(ReviewStep.QUESTION_SELECT);
        assertThat(questions.findByReviewIdOrderByIdAsc(id)).isEmpty();
        assertThat(jdbc.queryForList("SELECT s3_path FROM documents WHERE review_id = ?", String.class, id))
                .containsExactlyInAnyOrder("TERMS", "PRODUCT_GUIDE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "{\"questions\":{}}"})
    void 생성_응답_형식_오류로_생긴_0건은_실패한다(String payload) {
        long id = reviewWithDocuments();
        var base = SectionBench.mockServices().client();
        ResponsesClient client = request -> SectionQuestionGeneration.SCHEMA_NAME.equals(request.schemaName())
                ? new ResponsesClient.Completed(payload)
                : base.respond(request);

        assertThatThrownBy(() -> service(
                                client, mock(ResponsesClient.class), SectionPipelineTest.neverCorrect(), List.of("카드"))
                        .analyze(1L, id))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED);
                    assertThat(failure.getDetails()).containsEntry("stage", "QUESTION_GENERATION");
                });
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
    }

    @Test
    void 단계_도중_실패해도_실패한_단계를_붙여_거절하고_문서_업로드_단계로_돌아간다() {
        long id = reviewWithDocuments();

        assertThatThrownBy(() -> service(
                                SectionBench.mockServices().client(),
                                mock(ResponsesClient.class),
                                SectionPipelineTest.neverCorrect(),
                                List.of())
                        .analyze(1L, id))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails())
                                .containsEntry("reason", SectionQuestionPipeline.NO_PERSONA_PANEL)
                                .containsEntry("stage", "QUESTION_REVIEW"));
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "{\"issues\":{}}"})
    void 점수_응답이_잘못됐고_문항이_남지_않으면_실패한다(String payload) {
        long id = reviewWithDocuments();
        var base = SectionBench.mockServices().client();
        ResponsesClient client = request -> SectionRiderScoring.SCHEMA_NAME.equals(request.schemaName())
                ? new ResponsesClient.Completed(payload)
                : base.respond(request);
        assertThatThrownBy(() -> service(
                                client, mock(ResponsesClient.class), SectionPipelineTest.alwaysCorrect(), List.of("카드"))
                        .analyze(1L, id))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails())
                                .containsEntry("stage", "SECTION_SCOPE")
                                .containsEntry("reason", "SECTION_SCORING_FAILED"));
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
    }

    @Test
    void 일부_생성_응답이_불완전하고_나머지_후보가_탈락하면_실패한다() {
        long id = reviewWithDocuments();
        var base = SectionBench.mockServices();
        var generationCalls = new AtomicInteger();
        var judgeCalls = new AtomicInteger();
        ResponsesClient client = request -> {
            if (SectionQuestionGeneration.SCHEMA_NAME.equals(request.schemaName())
                    && generationCalls.incrementAndGet() == 1) {
                return new ResponsesClient.Incomplete("incomplete");
            }
            if (SectionQuestionReview.SCHEMA_NAME.equals(request.schemaName())) {
                judgeCalls.incrementAndGet();
            }
            return base.client().respond(request);
        };
        var lines = List.of(new SectionText.Line(3, "암 수술 1회당 지급"), new SectionText.Line(4, "질병 입원 1회당 지급"));
        var workflow = service(
                client,
                mock(ResponsesClient.class),
                SectionPipelineTest.alwaysCorrect(),
                List.of("카드"),
                false,
                null,
                base.search(),
                lines);
        assertThatThrownBy(() -> workflow.analyze(1L, id))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails())
                                .containsEntry("stage", "QUESTION_GENERATION")
                                .containsEntry("reason", "Incomplete"));
        assertThat(generationCalls.get()).isGreaterThan(1);
        assertThat(judgeCalls.get()).isPositive();
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
    }

    @Test
    void 구간_검색이_실패하면_생성기의_빈_배열을_성공으로_보지_않는다() {
        long id = reviewWithDocuments();
        var base = SectionBench.mockServices();
        ResponsesClient client = request -> SectionQuestionGeneration.SCHEMA_NAME.equals(request.schemaName())
                ? new ResponsesClient.Completed("{\"questions\":[]}")
                : base.client().respond(request);
        DisputeSearchService search = query -> {
            if ("GENERATING_QUESTIONS".equals(reviewPhase(id))) {
                throw new BusinessException(ErrorCode.AI_CALL_FAILED);
            }
            return base.search().search(query);
        };
        var workflow = service(
                client,
                mock(ResponsesClient.class),
                SectionPipelineTest.neverCorrect(),
                List.of("카드"),
                false,
                null,
                search,
                AnalysisBenchTest.SECTION_LINES);
        assertThatThrownBy(() -> workflow.analyze(1L, id))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails())
                                .containsEntry("stage", "QUESTION_GENERATION")
                                .containsEntry("reason", "DISPUTE_SEARCH_FAILED"));
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
    }

    @Test
    void 다시_쓰기를_켜면_찍기율이_낮아진_오답으로_저장하고_다시_쓰기_단계를_따로_남긴다() {
        long id = reviewWithDocuments();
        var calls = new AtomicInteger();
        var halfUntilRewritten =
                SectionPipelineTest.persona(texts -> texts.contains("2회") && calls.incrementAndGet() % 2 == 0, "1회");

        var result = service(
                        SectionBench.mockServices().client(),
                        mock(ResponsesClient.class),
                        halfUntilRewritten,
                        List.of("카드"),
                        true)
                .analyze(1L, id);

        assertThat(result.questions())
                .singleElement()
                .satisfies(q -> assertThat(q.options())
                        .extracting(ReviewQuestionAnalysisService.CreatedOption::optionText)
                        .containsExactlyInAnyOrder("1회", "6회", "8회"));
        assertThat(registry.get(AnalysisStageMetrics.NAME)
                        .tags("pipeline", "section", "stage", "QUESTION_REWRITE", "outcome", "success")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @Test
    void 다시_쓰기를_끄면_다시_쓰기_단계가_없다() {
        long id = reviewWithDocuments();

        service(
                        SectionBench.mockServices().client(),
                        mock(ResponsesClient.class),
                        SectionPipelineTest.neverCorrect(),
                        List.of("카드"))
                .analyze(1L, id);

        assertThat(registry.find(AnalysisStageMetrics.NAME)
                        .tags("stage", "QUESTION_REWRITE")
                        .timer())
                .isNull();
    }

    @Test
    void 큐_실행_경로에서도_section_방식으로_문항을_만들어_저장하고_작업을_성공으로_끝낸다() {
        long id = reviewWithDocuments();
        var terms = mock(ResponsesClient.class);
        var jobs = new ReviewAnalysisJobs(jdbc);
        var workflow = service(
                SectionBench.mockServices().client(), terms, SectionPipelineTest.neverCorrect(), List.of("카드"), jobs);

        workflow.submit(1L, id);
        assertThat(step(id)).isEqualTo(ReviewStep.ANALYZING);
        var jobId = jdbc.queryForObject("SELECT id FROM review_analysis_jobs WHERE review_id = ?", UUID.class, id);
        workflow.runQueued(jobId);

        assertThat(jdbc.queryForObject("SELECT state FROM review_analysis_jobs WHERE id = ?", String.class, jobId))
                .isEqualTo("SUCCEEDED");
        assertThat(step(id)).isEqualTo(ReviewStep.QUESTION_SELECT);
        assertThat(questions.findByReviewIdOrderByIdAsc(id)).singleElement();
        verifyNoInteractions(terms);
        assertThat(registry.get(AnalysisStageMetrics.NAME)
                        .tags("pipeline", "section", "stage", "QUESTION_SAVE", "outcome", "success")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @Test
    void 큐_실행_경로에서_section_방식이_실패하면_작업을_실패로_끝내고_문서_업로드_단계로_돌아간다() {
        long id = reviewWithDocuments();
        var jobs = new ReviewAnalysisJobs(jdbc);
        var base = SectionBench.mockServices().client();
        ResponsesClient client = request -> SectionQuestionReview.SCHEMA_NAME.equals(request.schemaName())
                ? new ResponsesClient.Incomplete("timeout")
                : base.respond(request);
        var workflow =
                service(client, mock(ResponsesClient.class), SectionPipelineTest.alwaysCorrect(), List.of("카드"), jobs);

        workflow.submit(1L, id);
        var jobId = jdbc.queryForObject("SELECT id FROM review_analysis_jobs WHERE review_id = ?", UUID.class, id);
        workflow.runQueued(jobId);

        assertThat(jdbc.queryForObject("SELECT state FROM review_analysis_jobs WHERE id = ?", String.class, jobId))
                .isEqualTo("FAILED");
        assertThat(step(id)).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(questions.findByReviewIdOrderByIdAsc(id)).isEmpty();
        var retry = service(base, mock(ResponsesClient.class), SectionPipelineTest.neverCorrect(), List.of("카드"));
        assertThat(retry.analyze(1L, id).questions()).hasSize(1);
    }

    private ReviewQuestionAnalysisService service(
            ResponsesClient sectionClient, ResponsesClient pdfClient, PersonaAi persona, List<String> cards) {
        return service(sectionClient, pdfClient, persona, cards, false, null);
    }

    private ReviewQuestionAnalysisService service(
            ResponsesClient sectionClient,
            ResponsesClient pdfClient,
            PersonaAi persona,
            List<String> cards,
            ReviewAnalysisJobs jobs) {
        return service(sectionClient, pdfClient, persona, cards, false, jobs);
    }

    private ReviewQuestionAnalysisService service(
            ResponsesClient sectionClient,
            ResponsesClient pdfClient,
            PersonaAi persona,
            List<String> cards,
            boolean rewrite) {
        return service(sectionClient, pdfClient, persona, cards, rewrite, null);
    }

    /** jobs 가 있으면 RabbitMQ 모드(#108): submit 은 작업만 저장하고, 실행은 runQueued 가 한다 */
    private ReviewQuestionAnalysisService service(
            ResponsesClient sectionClient,
            ResponsesClient pdfClient,
            PersonaAi persona,
            List<String> cards,
            boolean rewrite,
            ReviewAnalysisJobs jobs) {
        return service(
                sectionClient,
                pdfClient,
                persona,
                cards,
                rewrite,
                jobs,
                SectionBench.mockServices().search(),
                AnalysisBenchTest.SECTION_LINES);
    }

    private ReviewQuestionAnalysisService service(
            ResponsesClient sectionClient,
            ResponsesClient pdfClient,
            PersonaAi persona,
            List<String> cards,
            boolean rewrite,
            ReviewAnalysisJobs jobs,
            DisputeSearchService search,
            List<SectionText.Line> lines) {
        var services = SectionBench.mockServices();
        var section = new SectionQuestionPipeline(
                sectionClient,
                search,
                persona,
                () -> cards,
                mapper,
                new SectionQuestionPipeline.Settings("mock", "", "", "", services.commonNumbers(), rewrite),
                (storage, key, deadline) -> lines);
        return new ReviewQuestionAnalysisService(
                reviews,
                documents,
                new ReviewProductAnalyzer(
                        storage, pdfClient, mapper, new ReviewProductAnalyzer.Settings("test-model", null, null)),
                storage,
                pdfClient,
                search,
                questions,
                evidences,
                options,
                transactions,
                mapper,
                "test-model",
                null,
                null,
                Runnable::run,
                new ReviewAnalysisLease(jdbc, false),
                jobs,
                section,
                new AnalysisStageMetrics(registry));
    }

    private long reviewWithDocuments() {
        var review = reviews.save(
                Review.builder().member(members.findById(1L).orElseThrow()).build());
        for (DocumentType type : List.of(DocumentType.TERMS, DocumentType.PRODUCT_GUIDE)) {
            documents.save(Document.builder()
                    .review(review)
                    .documentType(type)
                    .s3Path(type.name())
                    .originalFilename(type.name() + ".pdf")
                    .version(1L)
                    .build());
        }
        return review.getId();
    }

    private ReviewStep step(long id) {
        return reviews.findById(id).orElseThrow().getCurrentStep();
    }

    private String reviewPhase(long id) {
        return jdbc.queryForObject("SELECT analysis_phase FROM reviews WHERE id = ?", String.class, id);
    }
}
