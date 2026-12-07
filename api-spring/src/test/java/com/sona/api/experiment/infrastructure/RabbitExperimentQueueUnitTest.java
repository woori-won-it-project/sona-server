package com.sona.api.experiment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sona.api.experiment.application.ExperimentRunner;
import com.sona.api.experiment.application.ExperimentRuns;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

class RabbitExperimentQueueUnitTest {
    private final ExperimentRuns jobs = mock(ExperimentRuns.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final RabbitExperimentQueue.Dispatch dispatch = new RabbitExperimentQueue.Dispatch(rabbit, jobs);
    private final long id = 71L;
    private final long next = 72L;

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
                .convertAndSend(eq(""), eq("sona.experiment.run"), eq(String.valueOf(id)), any(CorrelationData.class));

        dispatch.dispatch();

        var token = ArgumentCaptor.forClass(UUID.class);
        var correlation = ArgumentCaptor.forClass(CorrelationData.class);
        verify(jobs).claimDispatch(eq(id), token.capture());
        verify(rabbit).convertAndSend(eq(""), eq("sona.experiment.run"), eq(String.valueOf(id)), correlation.capture());
        assertThat(correlation.getValue().getId()).isEqualTo(token.getValue().toString());
        verify(jobs).settleDispatch(id, token.getValue(), ack);
    }

    @Test
    void skipsUnclaimedWorkAndStopsBatchWhenBrokerFails() {
        long later = 73L;
        when(jobs.dueForDispatch()).thenReturn(List.of(id, next, later));
        when(jobs.claimDispatch(eq(next), any(UUID.class))).thenReturn(true);
        doThrow(new AmqpException("broker unavailable"))
                .when(rabbit)
                .convertAndSend(
                        eq(""), eq("sona.experiment.run"), eq(String.valueOf(next)), any(CorrelationData.class));

        dispatch.dispatch();

        verify(jobs).claimDispatch(eq(id), any(UUID.class));
        verify(jobs, never()).claimDispatch(eq(later), any(UUID.class));
        verify(rabbit)
                .convertAndSend(
                        eq(""), eq("sona.experiment.run"), eq(String.valueOf(next)), any(CorrelationData.class));
        verifyNoMoreInteractions(rabbit);
        verify(jobs).settleDispatch(eq(next), any(UUID.class), eq(false));
    }

    @Test
    void runsValidPayloadAndDoesNotProcessDeadLettersOrMalformedIds() {
        var runner = mock(ExperimentRunner.class);
        var consumer = new RabbitExperimentQueue.Consumer(runner);
        consumer.run(String.valueOf(id));
        consumer.dead(String.valueOf(next));
        assertThatThrownBy(() -> consumer.run("malformed")).isInstanceOf(AmqpRejectAndDontRequeueException.class);

        verify(runner).runQueued(id);
        verifyNoMoreInteractions(runner);
    }
}
