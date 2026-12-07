package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;

class RabbitRevisionQueueUnitTest {
    private final RevisionJobs jobs = mock(RevisionJobs.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final RabbitRevisionQueue.Dispatch dispatch = new RabbitRevisionQueue.Dispatch(rabbit, jobs);
    private final UUID id = UUID.randomUUID();
    private final UUID next = UUID.randomUUID();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void settlesOnlyTheClaimUsedInThePublisherConfirmation(boolean ack) {
        when(jobs.dueForDispatch()).thenReturn(List.of(id));
        when(jobs.claimDispatch(eq(id), any(UUID.class))).thenReturn(true);
        doAnswer(invocation -> {
                    CorrelationData correlation = invocation.getArgument(3);
                    correlation.getFuture().complete(new CorrelationData.Confirm(ack, null));
                    return null;
                })
                .when(rabbit)
                .convertAndSend(eq(""), eq("sona.revision.run"), eq(String.valueOf(id)), any(CorrelationData.class));

        dispatch.dispatch();

        var token = ArgumentCaptor.forClass(UUID.class);
        var correlation = ArgumentCaptor.forClass(CorrelationData.class);
        verify(jobs).claimDispatch(eq(id), token.capture());
        verify(rabbit).convertAndSend(eq(""), eq("sona.revision.run"), eq(String.valueOf(id)), correlation.capture());
        assertThat(correlation.getValue().getId()).isEqualTo(token.getValue().toString());
        verify(jobs).settleDispatch(id, token.getValue(), ack);
    }

    @Test
    void skipsUnclaimedWorkAndStopsBatchWhenBrokerFails() {
        UUID later = UUID.randomUUID();
        when(jobs.dueForDispatch()).thenReturn(List.of(id, next, later));
        when(jobs.claimDispatch(eq(next), any(UUID.class))).thenReturn(true);
        doThrow(new AmqpException("broker unavailable"))
                .when(rabbit)
                .convertAndSend(eq(""), eq("sona.revision.run"), eq(String.valueOf(next)), any(CorrelationData.class));

        dispatch.dispatch();

        verify(jobs).claimDispatch(eq(id), any(UUID.class));
        verify(jobs, never()).claimDispatch(eq(later), any(UUID.class));
        verify(rabbit)
                .convertAndSend(eq(""), eq("sona.revision.run"), eq(String.valueOf(next)), any(CorrelationData.class));
        verifyNoMoreInteractions(rabbit);
        verify(jobs).settleDispatch(eq(next), any(UUID.class), eq(false));
    }

    @Test
    void runsValidPayloadAndDoesNotProcessDeadLettersOrMalformedIds() {
        var runner = mock(RevisionJobRunner.class);
        var consumer = new RabbitRevisionQueue.Consumer(runner);
        consumer.run(String.valueOf(id));
        consumer.dead(String.valueOf(next));
        assertThatThrownBy(() -> consumer.run("malformed")).isInstanceOf(AmqpRejectAndDontRequeueException.class);

        verify(runner).run(id);
        verifyNoMoreInteractions(runner);
    }

    @Test
    void declaresDurableQueuesAndWiresTheListenerFactory() {
        var config = new RabbitRevisionQueue();
        var main = config.revisionRunQueue();
        var dead = config.revisionDeadQueue();
        assertThat(main.getName()).isEqualTo("sona.revision.run");
        assertThat(main.isDurable()).isTrue();
        assertThat(main.getArguments())
                .containsEntry("x-queue-type", "quorum")
                .containsEntry("x-delivery-limit", 3)
                .containsEntry("x-dead-letter-routing-key", dead.getName());
        assertThat(dead.getName()).isEqualTo(main.getName() + ".dead");
        assertThat(dead.isDurable()).isTrue();

        var configurer = mock(SimpleRabbitListenerContainerFactoryConfigurer.class);
        var connection = mock(ConnectionFactory.class);
        var factory = config.revisionListenerFactory(configurer, connection);
        verify(configurer).configure(factory, connection);
        assertThat(config.revisionDispatchScheduler().getThreadNamePrefix()).startsWith("revision-");
    }
}
