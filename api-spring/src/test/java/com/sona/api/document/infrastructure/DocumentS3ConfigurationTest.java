package com.sona.api.document.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sona.api.document.application.DocumentPdfParser;
import com.sona.api.document.application.DocumentRegistrationService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.member.domain.MemberRepository;
import com.sona.api.review.domain.ReviewRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

class DocumentS3ConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(DocumentS3Configuration.class, DocumentRegistrationConfiguration.class);

    @Test
    void 버킷_설정이_없으면_기존_컨텍스트에서_문서_S3를_만들지_않는다() {
        runner.withPropertyValues("spring.profiles.active=local")
                .run(context -> assertThat(context).doesNotHaveBean(DocumentStorage.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mock", "test"})
    void 로컬_버킷_설정이_있어도_테스트_프로필에서는_S3를_만들지_않는다(String profile) {
        runner.withPropertyValues("spring.profiles.active=" + profile, "SONA_DOCUMENT_S3_BUCKET=fake-bucket")
                .run(context -> assertThat(context).doesNotHaveBean(DocumentStorage.class));
    }

    @Test
    void local_설정으로_저장소와_파서가_연결되며_자격증명을_조회하지_않고_기동한다() {
        runner.withPropertyValues(
                        "spring.profiles.active=local",
                        "SONA_DOCUMENT_S3_BUCKET=fake-bucket",
                        "SONA_DOCUMENT_S3_REGION=ap-northeast-2",
                        "SONA_DOCUMENT_S3_PREFIX=fake/",
                        "SONA_DOCUMENT_S3_PROFILE=unconfigured-test-profile")
                .withBean(MemberRepository.class, () -> mock(MemberRepository.class))
                .withBean(ReviewRepository.class, () -> mock(ReviewRepository.class))
                .withBean(DocumentRepository.class, () -> mock(DocumentRepository.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .run(context -> {
                    assertThat(context)
                            .hasSingleBean(DocumentStorage.class)
                            .hasSingleBean(DocumentPdfParser.class)
                            .hasSingleBean(DocumentRegistrationService.class);
                    var connection = context.getBean(DocumentS3Configuration.DocumentS3Connection.class);
                    assertThat(connection.credentials()).isNotNull();
                    assertThat(connection.presigner()).isNotNull();
                });
    }
}
