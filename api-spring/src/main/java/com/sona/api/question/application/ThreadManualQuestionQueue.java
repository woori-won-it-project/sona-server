package com.sona.api.question.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sona.question.manual-queue", havingValue = "thread", matchIfMissing = true)
class ThreadManualQuestionQueue {
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler manualQuestionThreadScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("manual-question-local-");
        return scheduler;
    }

    @Bean
    Worker manualQuestionThreadWorker(ManualQuestionJobs jobs, ManualQuestionJobService service) {
        return new Worker(jobs, service);
    }

    record Worker(ManualQuestionJobs jobs, ManualQuestionJobService service) {
        @Scheduled(fixedDelay = 2_000, scheduler = "manualQuestionThreadScheduler")
        void work() {
            jobs.recover();
            jobs.due().forEach(service::run);
        }
    }
}
