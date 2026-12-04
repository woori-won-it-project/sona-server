package com.sona.api.document.infrastructure;

import com.sona.api.document.application.DocumentStorage;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration(proxyBeanMethods = false)
@Profile("!mock & !test")
@ConditionalOnProperty(name = "SONA_DOCUMENT_S3_BUCKET")
class DocumentS3Configuration {

    @Bean(destroyMethod = "close")
    DocumentS3Connection documentS3Connection(
            Environment environment,
            @Value("${SONA_DOCUMENT_S3_REGION}") String region,
            @Value("${SONA_DOCUMENT_S3_PROFILE:}") String localProfile) {
        var builder = S3Client.builder()
                .region(Region.of(region))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(60))
                        .apiCallAttemptTimeout(Duration.ofSeconds(55))
                        // Put 응답이 유실된 뒤 SDK 재시도의 412를 다른 요청 객체와 혼동하지 않는다.
                        .retryStrategy(retry -> retry.maxAttempts(1)));
        // 프로필 이미지 서명 URL 도 문서 S3 와 같은 리전·자격증명(같은 IAM 권한)으로 서명한다
        var presigner = S3Presigner.builder().region(Region.of(region));
        if (environment.acceptsProfiles(Profiles.of("local & !prod")) && !localProfile.isBlank()) {
            var credentials = ProfileCredentialsProvider.create(localProfile);
            try {
                return new DocumentS3Connection(
                        builder.credentialsProvider(credentials).build(),
                        presigner.credentialsProvider(credentials).build(),
                        credentials);
            } catch (RuntimeException failure) {
                credentials.close();
                throw failure;
            }
        }
        return new DocumentS3Connection(builder.build(), presigner.build(), null);
    }

    @Bean
    DocumentStorage documentStorage(
            DocumentS3Connection connection,
            @Value("${SONA_DOCUMENT_S3_BUCKET}") String bucket,
            @Value("${SONA_DOCUMENT_S3_PREFIX}") String prefix) {
        return new S3DocumentStorage(connection.client(), connection.presigner(), bucket, prefix);
    }

    record DocumentS3Connection(S3Client client, S3Presigner presigner, ProfileCredentialsProvider credentials)
            implements AutoCloseable {
        @Override
        public void close() {
            try {
                client.close();
            } finally {
                try {
                    presigner.close();
                } finally {
                    if (credentials != null) {
                        credentials.close();
                    }
                }
            }
        }
    }
}
