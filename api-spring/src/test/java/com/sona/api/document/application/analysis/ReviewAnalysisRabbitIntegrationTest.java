package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.member.domain.Member;
import com.sona.api.member.domain.MemberRepository;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStep;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "SONA_ANALYSIS_RABBIT_PORT", matches = "[0-9]+")
class ReviewAnalysisRabbitIntegrationTest {
    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ReviewRepository reviews;

    @Autowired
    private MemberRepository members;

    @Autowired
    private DocumentRepository documents;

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

    @Test
    void resumesDurableDispatchAndSavesQuestionsOnceAfterWorkerAndAckLoss() throws Exception {
        var member = members.save(Member.builder()
                .employeeNumber("queue-" + UUID.randomUUID().toString().substring(0, 8))
                .name("Queue test")
                .passwordHash("unused")
                .build());
        var review = reviews.save(Review.builder().member(member).build());
        for (var type : new DocumentType[] {DocumentType.TERMS, DocumentType.PRODUCT_GUIDE}) {
            documents.save(Document.builder()
                    .review(review)
                    .documentType(type)
                    .s3Path(type.name())
                    .originalFilename(type.name() + ".pdf")
                    .version(1L)
                    .build());
        }

        var jobs = new ReviewAnalysisJobs(jdbc);
        var lease = new ReviewAnalysisLease(jdbc, false);
        var calls = new AtomicInteger();
        var accepting = workflow(jobs, lease, calls);
        accepting.submit(member.getId(), review.getId());
        UUID jobId = jobs.dueForDispatch().getFirst();
        assertThat(reviews.findById(review.getId()).orElseThrow().getCurrentStep())
                .isEqualTo(ReviewStep.ANALYZING);
        assertThat(calls).hasValue(0);

        var publisher = connection();
        var firstDelivery = connection();
        var secondDelivery = connection();
        var finalDelivery = connection();
        try {
            var admin = new RabbitAdmin(publisher);
            var rabbit = new RabbitTemplate(publisher);
            rabbit.setMandatory(true);
            // New runtime, with the original HTTP-side service never attempting to publish.
            var worker = workflow(new ReviewAnalysisJobs(jdbc), new ReviewAnalysisLease(jdbc, false), calls);
            var dispatch = new RabbitReviewAnalysisQueue.Dispatch(rabbit, jobs);
            var consumer = new RabbitReviewAnalysisQueue.Consumer(worker);
            dispatch.dispatch(); // The run queue has not yet been declared, so mandatory publishing is returned.
            assertThat(state(jobId)).isEqualTo("PENDING");
            assertThat(jobs.dueForDispatch()).doesNotContain(jobId);

            var topology = new RabbitReviewAnalysisQueue();
            admin.declareQueue(topology.reviewAnalysisDeadQueue());
            admin.declareQueue(topology.reviewAnalysisRunQueue());
            makeDispatchDue(jobId);
            dispatch.dispatch();
            assertThat(state(jobId)).isEqualTo("QUEUED");

            var interruptedChannel = firstDelivery.createConnection().createChannel(false);
            assertThat(payload(take(interruptedChannel))).isEqualTo(jobId.toString());
            UUID oldAttempt = UUID.randomUUID();
            assertThat(lease.claimQueued(review.getId(), jobId, oldAttempt)).isTrue();
            assertThat(jobs.start(jobId, oldAttempt)).isTrue();
            firstDelivery.destroy(); // Worker process terminates before acknowledging the first delivery.
            var lostAckChannel = secondDelivery.createConnection().createChannel(false);
            var activeDuplicate = take(lostAckChannel);
            assertThat(activeDuplicate.getEnvelope().isRedeliver()).isTrue();
            consumer.run(payload(activeDuplicate));
            lostAckChannel.basicAck(activeDuplicate.getEnvelope().getDeliveryTag(), false);
            assertThat(calls).hasValue(0);
            jdbc.update("""
                    UPDATE reviews SET analysis_lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1' SECOND
                    WHERE id = ?
                    """, review.getId());

            recoverAndDispatchWithoutAi(lease, jobId);
            assertThat(state(jobId)).isEqualTo("QUEUED");
            assertThat(lease.finish(review.getId(), oldAttempt, true)).isFalse();

            consumer.run(payload(take(lostAckChannel)));
            assertThat(state(jobId)).isEqualTo("SUCCEEDED");
            int completedCalls = calls.get();
            assertThat(completedCalls).isPositive();
            secondDelivery.destroy(); // Result committed, but no consumer ACK reached the broker.

            var channel = finalDelivery.createConnection().createChannel(false);
            var redelivery = take(channel);
            assertThat(redelivery.getEnvelope().isRedeliver()).isTrue();
            consumer.run(payload(redelivery));
            channel.basicAck(redelivery.getEnvelope().getDeliveryTag(), false);
            assertThat(calls).hasValue(completedCalls);
            assertThat(questions.findByReviewIdOrderByIdAsc(review.getId())).hasSize(1);
            assertThat(reviews.findById(review.getId()).orElseThrow().getCurrentStep())
                    .isEqualTo(ReviewStep.QUESTION_SELECT);
            assertThat(jobs.find(jobId).orElseThrow().runs()).isEqualTo(2);
        } finally {
            firstDelivery.destroy();
            secondDelivery.destroy();
            finalDelivery.destroy();
            publisher.destroy();
        }
    }

    private ReviewQuestionAnalysisService workflow(
            ReviewAnalysisJobs jobs, ReviewAnalysisLease lease, AtomicInteger calls) throws Exception {
        var storage = mock(DocumentStorage.class);
        byte[] terms = PdfFixture.pdf("Cover", "Article 1 (Payment)\n1. Pay in 30% after proof.");
        byte[] guide = PdfFixture.pdf("Cover", "Pay after proof.");
        when(storage.get(anyString()))
                .thenAnswer(request ->
                        Optional.of(new ByteArrayInputStream("TERMS".equals(request.getArgument(0)) ? terms : guide)));
        ResponsesClient client = request -> {
            calls.incrementAndGet();
            return switch (request.schemaName()) {
                case "review_product_analysis" -> new Completed(ReviewProductAnalyzerTest.PRODUCT_JSON);
                case "review_question_drafts" ->
                    new Completed(QuestionDraftOutputTest.wrap(QuestionDraftOutputTest.DRAFT));
                case QuestionReasonRewriter.SCHEMA_NAME -> new Completed("{\"Q1\":\"Check the proof requirement.\"}");
                default -> throw new AssertionError(request.schemaName());
            };
        };
        var settings = new ReviewProductAnalyzer.Settings("queue-test", null, Duration.ofMinutes(2));
        return new ReviewQuestionAnalysisService(
                reviews,
                documents,
                new ReviewProductAnalyzer(storage, client, mapper, settings),
                storage,
                client,
                query -> java.util.List.of(),
                questions,
                evidences,
                options,
                transactions,
                mapper,
                "queue-test",
                null,
                Duration.ofMinutes(2),
                ignored -> {
                    throw new AssertionError("Thread fallback used");
                },
                lease,
                jobs);
    }

    private void recoverAndDispatchWithoutAi(ReviewAnalysisLease lease, UUID jobId) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration.class))
                .withUserConfiguration(RabbitReviewAnalysisQueue.class)
                .withPropertyValues(
                        "sona.question.analysis.queue=rabbit",
                        "spring.rabbitmq.host=127.0.0.1",
                        "spring.rabbitmq.port=" + System.getenv("SONA_ANALYSIS_RABBIT_PORT"),
                        "spring.rabbitmq.username=sona_test",
                        "spring.rabbitmq.password=sona_test",
                        "spring.rabbitmq.publisher-confirm-type=correlated",
                        "spring.rabbitmq.publisher-returns=true")
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(PlatformTransactionManager.class, () -> transactions)
                .withBean(ReviewAnalysisLease.class, () -> lease)
                .withBean(ReviewQuestionAnalysis.class, () -> (memberId, reviewId) -> {
                    throw new AssertionError("AI is unavailable");
                })
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var listener = context.getBean(RabbitListenerEndpointRegistry.class)
                            .getListenerContainer("reviewAnalysisRunListener");
                    assertThat(listener).isNotNull();
                    assertThat(listener.isRunning()).isFalse();
                    context.getBean(ReviewAnalysisRecovery.class).recoverExpired();
                    assertThat(state(jobId)).isEqualTo("PENDING");
                    context.getBean(RabbitReviewAnalysisQueue.Dispatch.class).dispatch();
                    assertThat(state(jobId)).isEqualTo("QUEUED");
                });
    }

    private void makeDispatchDue(UUID jobId) {
        jdbc.update("UPDATE review_analysis_jobs SET dispatch_after = CURRENT_TIMESTAMP WHERE id = ?", jobId);
    }

    private String state(UUID jobId) {
        return jdbc.queryForObject("SELECT state FROM review_analysis_jobs WHERE id = ?", String.class, jobId);
    }

    private static CachingConnectionFactory connection() {
        var factory =
                new CachingConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("SONA_ANALYSIS_RABBIT_PORT")));
        factory.setUsername("sona_test");
        factory.setPassword("sona_test");
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        factory.setPublisherReturns(true);
        return factory;
    }

    private static GetResponse take(Channel channel) throws Exception {
        for (int poll = 0; poll < 100; poll++) {
            var result = channel.basicGet(RabbitReviewAnalysisQueue.RUN_QUEUE, false);
            if (result != null) {
                return result;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("No review analysis delivery arrived");
    }

    private static String payload(GetResponse message) {
        return new String(message.getBody(), StandardCharsets.UTF_8);
    }
}
