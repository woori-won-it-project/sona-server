package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeSearchService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.persona.ai.PersonaAi;
import com.sona.api.persona.domain.PersonaRepository;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.ReviewRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 공용 서버처럼 프로필이 mock·test 가 아니고 분석 모델·OPENAI_API_KEY 가 없을 때도 컨텍스트가 뜨는지 (이슈 #69).
 * 이 설정 클래스와 의존 객체(가짜)만 올려 확인한다.
 */
class ReviewQuestionAnalysisConfigurationTest {

    private final ApplicationContextRunner withoutStorage = new ApplicationContextRunner()
            .withUserConfiguration(ReviewQuestionAnalysisConfiguration.class)
            .withBean(ReviewRepository.class, () -> mock(ReviewRepository.class))
            .withBean(DocumentRepository.class, () -> mock(DocumentRepository.class))
            .withBean(DisputeSearchService.class, () -> mock(DisputeSearchService.class))
            .withBean(QuestionRepository.class, () -> mock(QuestionRepository.class))
            .withBean(QuestionEvidenceRepository.class, () -> mock(QuestionEvidenceRepository.class))
            .withBean(QuestionOptionRepository.class, () -> mock(QuestionOptionRepository.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));

    private final ApplicationContextRunner runner =
            withoutStorage.withBean(DocumentStorage.class, () -> mock(DocumentStorage.class));

    @Test
    void 문서_저장소가_없어도_컨텍스트가_뜨고_분석_요청만_저장소_사용_불가로_거절한다() {
        withoutStorage
                .withPropertyValues(
                        "sona.question.analysis.model=gpt-test",
                        "sona.question.validation.model=",
                        "OPENAI_API_KEY=sk-test")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var analysis = context.getBean(ReviewQuestionAnalysis.class);
                    assertThat(analysis).isNotInstanceOf(ReviewQuestionAnalysisService.class);
                    assertThatThrownBy(() -> analysis.submit(1L, 1L))
                            .isInstanceOfSatisfying(BusinessException.class, e -> {
                                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.STORAGE_UNAVAILABLE);
                                assertThat(e.getDetails())
                                        .containsEntry("reason", "REVIEW_ANALYSIS_STORAGE_UNAVAILABLE");
                            });
                });
    }

    @Test
    void 모델과_키가_없어도_컨텍스트가_뜨고_분석_요청만_AI_사용_불가로_거절한다() {
        runner.withPropertyValues("sona.question.analysis.model=", "sona.question.validation.model=", "OPENAI_API_KEY=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertUnavailable(context.getBean(ReviewQuestionAnalysis.class));
                });
    }

    // 모든 경우에 세 값을 명시한다 (개발 PC 의 OS 환경변수 OPENAI_API_KEY 등에 결과가 흔들리지 않게)

    @Test
    void 모델만_있고_키가_없으면_분석_요청을_거절한다() {
        runner.withPropertyValues(
                        "sona.question.analysis.model=gpt-test", "sona.question.validation.model=", "OPENAI_API_KEY=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertUnavailable(context.getBean(ReviewQuestionAnalysis.class));
                });
    }

    @Test
    void 키만_있고_모델이_없으면_분석_요청을_거절한다() {
        runner.withPropertyValues(
                        "sona.question.analysis.model=", "sona.question.validation.model=", "OPENAI_API_KEY=sk-test")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertUnavailable(context.getBean(ReviewQuestionAnalysis.class));
                });
    }

    @Test
    void 모델과_키가_있으면_지금처럼_실제_분석_서비스를_만든다() {
        runner.withPropertyValues(
                        "sona.question.analysis.model=gpt-test",
                        "sona.question.validation.model=",
                        "OPENAI_API_KEY=sk-test")
                .run(context -> assertThat(context.getBean(ReviewQuestionAnalysis.class))
                        .isInstanceOf(ReviewQuestionAnalysisService.class));
    }

    @Test
    void 분석_모델이_비어_있으면_검증_모델로_넘어간다() {
        runner.withPropertyValues(
                        "sona.question.analysis.model=",
                        "sona.question.validation.model=gpt-test",
                        "OPENAI_API_KEY=sk-test")
                .run(context -> assertThat(context.getBean(ReviewQuestionAnalysis.class))
                        .isInstanceOf(ReviewQuestionAnalysisService.class));
    }

    @Test
    void 방식_설정이_없으면_pdf_방식이다() {
        runner.withPropertyValues(
                        "sona.question.analysis.model=gpt-test",
                        "sona.question.validation.model=",
                        "OPENAI_API_KEY=sk-test")
                .run(context -> {
                    var analysis = context.getBean(ReviewQuestionAnalysis.class);
                    assertThat(analysis).isInstanceOf(ReviewQuestionAnalysisService.class);
                    assertThat(ReflectionTestUtils.getField(analysis, "section"))
                            .isNull();
                });
    }

    @Test
    void section_이면_같은_분석_서비스에_section_단계를_넣는다() {
        runner.withBean(PersonaAi.class, () -> mock(PersonaAi.class))
                .withBean(PersonaRepository.class, () -> mock(PersonaRepository.class))
                .withPropertyValues(
                        "sona.question.pipeline=section",
                        "sona.question.analysis.model=gpt-test",
                        "sona.question.validation.model=",
                        "OPENAI_API_KEY=sk-test")
                .run(context -> {
                    var analysis = context.getBean(ReviewQuestionAnalysis.class);
                    assertThat(analysis).isInstanceOf(ReviewQuestionAnalysisService.class);
                    assertThat(ReflectionTestUtils.getField(analysis, "section"))
                            .isInstanceOf(SectionQuestionPipeline.class);
                });
    }

    @Test
    void 모르는_방식이면_컨텍스트는_뜨고_분석_요청만_거절한다() {
        runner.withPropertyValues(
                        "sona.question.pipeline=sections",
                        "sona.question.analysis.model=gpt-test",
                        "sona.question.validation.model=",
                        "OPENAI_API_KEY=sk-test")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var analysis = context.getBean(ReviewQuestionAnalysis.class);
                    assertThat(analysis).isNotInstanceOf(ReviewQuestionAnalysisService.class);
                    assertThatThrownBy(() -> analysis.submit(1L, 1L))
                            .isInstanceOfSatisfying(BusinessException.class, e -> {
                                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED);
                                assertThat(e.getDetails()).containsEntry("reason", "UNKNOWN_ANALYSIS_PIPELINE");
                            });
                });
    }

    private static void assertUnavailable(ReviewQuestionAnalysis analysis) {
        assertThat(analysis).isNotInstanceOf(ReviewQuestionAnalysisService.class);
        assertThatThrownBy(() -> analysis.submit(1L, 1L)).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED);
            assertThat(e.getDetails()).containsEntry("reason", "REVIEW_ANALYSIS_AI_UNAVAILABLE");
        });
    }
}
