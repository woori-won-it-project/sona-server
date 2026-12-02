package com.sona.api.revision.application;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 수정 제안 작업 공통 빈 (이슈 #114). 누가 실행을 시작하는지는 {@code sona.revision.queue} 로 정한다:
 * rabbit = {@link RabbitRevisionQueue} (local·prod), thread = {@link ThreadRevisionLauncher} (mock·test, 기본값).
 */
@Configuration(proxyBeanMethods = false)
class RevisionJobConfiguration {

    @Bean
    RevisionJobs revisionJobs(JdbcTemplate jdbc) {
        return new RevisionJobs(jdbc);
    }

    @Bean
    RevisionJobLease revisionJobLease(RevisionJobs jobs) {
        return new RevisionJobLease(jobs);
    }

    @Bean
    RevisionJobRunner revisionJobRunner(
            RevisionJobs jobs,
            RevisionJobLease lease,
            RevisionSuggestionService service,
            PlatformTransactionManager transactions) {
        return new RevisionJobRunner(jobs, lease, service, transactions);
    }
}
