package com.sona.api.experiment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sona.api.experiment.application.ExperimentRuns;
import com.sona.api.experiment.application.ExperimentSteps;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ExperimentQueueRecoveryUnitTest {
    @Test
    void countsOnlyOwnedRecoveriesAndContinuesAfterPersistenceError() {
        var runs = mock(ExperimentRuns.class);
        var steps = mock(ExperimentSteps.class);
        var retry = expired(71, 2);
        var concurrent = expired(72, 2);
        var broken = expired(73, 3);
        var exhausted = expired(74, 3);
        when(runs.expired()).thenReturn(List.of(retry, concurrent, broken, exhausted));
        when(runs.requeue(retry)).thenReturn(true);
        when(steps.failExhausted(broken)).thenThrow(new IllegalStateException("database unavailable"));
        when(steps.failExhausted(exhausted)).thenReturn(true);
        var metrics = new SimpleMeterRegistry();
        try {
            new RabbitExperimentQueue().experimentRecovery(runs, steps, metrics).recoverExpired();

            verify(runs).requeue(retry);
            verify(runs).requeue(concurrent);
            verify(steps).failExhausted(exhausted);
            assertThat(metrics.get("sona.experiment.recovered")
                            .tag("result", "requeued")
                            .counter()
                            .count())
                    .isEqualTo(1);
            assertThat(metrics.get("sona.experiment.recovered")
                            .tag("result", "failed")
                            .counter()
                            .count())
                    .isEqualTo(1);
        } finally {
            metrics.close();
        }
    }

    @Test
    void declaresQuorumQueueWithDurableDeadLetterDestination() {
        var config = new RabbitExperimentQueue();
        var runQueue = config.experimentRunQueue();
        var deadQueue = config.experimentDeadQueue();
        assertThat(runQueue.isDurable()).isTrue();
        assertThat(deadQueue.isDurable()).isTrue();
        assertThat(runQueue.getArguments())
                .containsEntry("x-queue-type", "quorum")
                .containsEntry("x-dead-letter-routing-key", deadQueue.getName());
        assertThat(config.experimentDispatchScheduler().getThreadNamePrefix()).startsWith("experiment-");
    }

    private static ExperimentRuns.Expired expired(long id, int runs) {
        return new ExperimentRuns.Expired(id, UUID.randomUUID(), runs, "worker");
    }
}
