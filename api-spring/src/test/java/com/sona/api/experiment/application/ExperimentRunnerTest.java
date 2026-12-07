package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.experiment.application.ExperimentSteps.GradedAnswer;
import com.sona.api.experiment.application.ExperimentSteps.Reusable;
import com.sona.api.experiment.application.RunPlan.PersonaSlot;
import com.sona.api.experiment.application.RunPlan.QuestionSnapshot;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.persona.ai.PersonaAi;
import com.sona.api.persona.ai.PersonaAi.GeneratedOptions;
import com.sona.api.persona.ai.PersonaAi.Memo;
import com.sona.api.persona.ai.PersonaAi.PersonaAnswer;
import com.sona.api.persona.ai.PersonaAi.QuestionBrief;
import com.sona.api.persona.ai.PersonaAi.WrongOption;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.domain.InfoPath;
import com.sona.api.persona.engine.PersonaProfile;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

class ExperimentRunnerTest {
    private final ExperimentSteps steps = mock(ExperimentSteps.class);
    private final PersonaAi ai = mock(PersonaAi.class);
    private final FairPersonaExecutor executor = mock(FairPersonaExecutor.class);
    private final ExperimentRuns runs = mock(ExperimentRuns.class);
    private final ExperimentLease lease = mock(ExperimentLease.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ExperimentRunner runner = new ExperimentRunner(steps, ai, executor, runs, lease, "worker", meters);

    @Test
    void generatesMissingOptionsGradesAnswerAndCompletesSameAttempt() {
        claimed();
        var text = "The policy pays only after 90 days.";
        var profile = new PersonaProfile(5L, FinancialLiteracy.HIGH, 1.0, null, 1.0, 0.0);
        var slot = new PersonaSlot(40L, profile, InfoPath.GUIDE, "Answer card", "Reading card");
        var question = new QuestionSnapshot(30L, "When can I claim?", "YES", "After 90 days");
        var plan = new RunPlan(10L, true, 2L, text, text.length(), null, null, List.of(slot), List.of(question));
        when(steps.prepare(10L)).thenReturn(plan);
        when(steps.questionsWithoutOptions(List.of(30L))).thenReturn(List.of(30L));
        var generated = new GeneratedOptions(
                30L,
                "After 90 days",
                List.of(new WrongOption("Immediately", true), new WrongOption("One year", false)),
                List.of("90 days"));
        when(ai.generateOptions(text, List.of(new QuestionBrief(30L, question.questionText(), "YES", "After 90 days"))))
                .thenReturn(List.of(generated));
        when(steps.loadOptions(List.of(30L)))
                .thenReturn(Map.of(
                        30L,
                        List.of(
                                new Grader.Option("A", "After 90 days", true, false),
                                new Grader.Option("B", "Immediately", false, true),
                                new Grader.Option("C", "One year", false, false))));
        when(steps.loadKeyPhrases(List.of(30L))).thenReturn(Map.of(30L, List.of("90 days")));
        when(steps.reusableOf(null, 40L)).thenReturn(Reusable.NONE);
        when(steps.hardTermsOf(null)).thenReturn(null);
        when(ai.extractHardTerms(text)).thenReturn(List.of("deductible"));
        when(ai.writeMemo(anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(new Memo("Clear", List.of("90 days")));
        when(ai.answer(anyString(), anyString(), anyList()))
                .thenReturn(List.of(new PersonaAnswer(30L, "A", "Wait period", List.of(1))));
        when(executor.submit(eq(10L), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return CompletableFuture.completedFuture(null);
        });

        runner.runQueued(10L);

        var attempt = trackedAttempt();
        verify(steps).saveOptions(List.of(generated), text);
        verify(steps).recordHardTerms(10L, List.of("deductible"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GradedAnswer>> answers = ArgumentCaptor.forClass(List.class);
        verify(steps)
                .saveResult(eq(10L), eq(attempt), eq(40L), anyString(), any(), any(), answers.capture(), anyList());
        assertThat(answers.getValue()).singleElement().satisfies(answer -> {
            assertThat(answer.questionId()).isEqualTo(30L);
            assertThat(answer.option()).isEqualTo("A");
            assertThat(answer.result()).isEqualTo(GradingResult.CORRECT);
            assertThat(answer.memoLines()).containsExactly(1);
        });
        verify(steps).complete(10L, attempt);
        verify(lease).untrack(attempt);
        assertThat(meters.get("sona.experiment.runs")
                        .tag("outcome", "success")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @Test
    void duplicateQueueDeliverySkipsExecution() {
        runner.runQueued(10L);
        verify(steps, never()).prepare(10L);
        verifyNoInteractions(lease, ai, executor);
        assertThat(meters.get("sona.experiment.started").counter().count()).isZero();
    }

    @Test
    void invalidSetupMarksAttemptFailed() {
        claimed();
        when(steps.prepare(10L)).thenThrow(new IllegalStateException("No guide"));

        runner.runQueued(10L);

        var attempt = trackedAttempt();
        verify(steps).failRun(10L, attempt);
        verify(lease).untrack(attempt);
        verifyNoInteractions(runs, ai);
        assertThat(meters.get("sona.experiment.runs")
                        .tag("outcome", "failure")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @Test
    void databaseFailureReleasesLeaseForRetry() {
        claimed();
        when(steps.prepare(10L)).thenThrow(new DataAccessResourceFailureException("DB unavailable"));

        runner.runQueued(10L);

        var attempt = trackedAttempt();
        verify(runs).release(10L, attempt);
        verify(steps, never()).failRun(eq(10L), any());
        verify(lease).untrack(attempt);
    }

    @Test
    void leaseLostLeavesNewOwnerInControl() {
        claimed();
        when(steps.prepare(10L)).thenThrow(new ExperimentLeaseLostException(10L));

        runner.runQueued(10L);

        var attempt = trackedAttempt();
        verify(lease).untrack(attempt);
        verify(steps, never()).failRun(eq(10L), any());
        verifyNoInteractions(runs, ai);
    }

    private void claimed() {
        when(steps.claimForRun(eq(10L), any(), eq("worker"))).thenReturn(true);
    }

    private UUID trackedAttempt() {
        var attempt = ArgumentCaptor.forClass(UUID.class);
        verify(lease).track(eq(10L), attempt.capture());
        return attempt.getValue();
    }
}
