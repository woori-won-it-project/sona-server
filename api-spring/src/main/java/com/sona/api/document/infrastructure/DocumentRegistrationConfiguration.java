package com.sona.api.document.infrastructure;

import com.sona.api.document.application.DocumentPdfParser;
import com.sona.api.document.application.DocumentRegistrationService;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.member.domain.MemberRepository;
import com.sona.api.review.domain.ReviewRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@Profile("!mock & !test")
@ConditionalOnProperty(name = "SONA_DOCUMENT_S3_BUCKET")
class DocumentRegistrationConfiguration {

    @Bean
    DocumentPdfParser documentPdfParser() {
        return new DocumentPdfParser();
    }

    @Bean
    DocumentRegistrationService documentRegistrationService(
            DocumentStorage storage,
            MemberRepository members,
            ReviewRepository reviews,
            DocumentRepository documents,
            PlatformTransactionManager transactions,
            @Value("${SONA_DOCUMENT_S3_PREFIX}") String prefix) {
        return new DocumentRegistrationService(storage, members, reviews, documents, transactions, prefix);
    }
}
