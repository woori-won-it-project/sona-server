package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.revision.ai.RevisionAi;
import com.sona.api.revision.api.RevisionBulkRequest;
import com.sona.api.revision.api.RevisionBulkResponse;
import com.sona.api.revision.api.RevisionJobResponse;
import com.sona.api.revision.api.RevisionListResponse;
import com.sona.api.revision.domain.RevisionJobState;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 같은 문항으로 POST 가 동시에 두 번 오면 (버튼 두 번, 이슈 #98·#114) 작업은 하나, 둘 다 같은 jobId 를 받는다. 500·409 없음.
 * 두 요청이 동일한 작업 상태를 읽은 뒤 문항 잠금을 경쟁하도록 만든다. 끝난 작업 행이 있는 상태도 본다.
 * mock 프로필 검수 3 으로 실험을 한 번 돌려 쓴다 (페르소나·수정 제안 AI 는 mock).
 */
@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:h2:mem:sona-revision-race;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")
@ActiveProfiles("mock")
@AutoConfigureMockMvc
class RevisionSubmitRaceTest {
    private static final long MEMBER = 1L;
    private static long experiment;

    @Autowired
    private RevisionSuggestionService service;

    @Autowired
    private RevisionJobRunner runner;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private RevisionJobs jobs;

    @MockitoSpyBean
    private RevisionAi revisionAi;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    /** 검수 3 으로 첫 실험을 돌려 완료시킨다 (테스트 클래스에서 한 번) */
    @BeforeEach
    void completedExperiment() throws Exception {
        if (experiment != 0) {
            jdbc.update("DELETE FROM revision_suggestion_jobs WHERE experiment_id = ?", experiment);
            jdbc.update("DELETE FROM revision_suggestions WHERE experiment_id = ?", experiment);
            return;
        }
        mockMvc.perform(put("/api/v1/reviews/3/personas")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"personaIds\":[1,2,6,10]}"))
                .andExpect(status().isOk());
        String body = mockMvc.perform(post("/api/v1/reviews/3/experiments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"experimentType\":\"INITIAL\",\"parentExperimentId\":null}"))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getContentAsString();
        long id = objectMapper.readTree(body).at("/data/experimentId").asLong();
        for (int i = 0; i < 200; i++) {
            String state = objectMapper
                    .readTree(mockMvc.perform(get("/api/v1/experiments/" + id))
                            .andReturn()
                            .getResponse()
                            .getContentAsString())
                    .at("/data/status")
                    .asText();
            if (!"RUNNING".equals(state)) {
                assertThat(state).isEqualTo("COMPLETED");
                experiment = id;
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("experiment did not finish");
    }

    @Test
    void 처음_요청이_동시에_두_번_와도_작업은_하나_같은_jobId() throws Exception {
        long questionId = sourceQuestion(0);

        List<RevisionJobResponse> responses = submitTwiceAtOnce(questionId);

        assertSameSingleJob(questionId, responses);
    }

    @Test
    void 끝난_작업이_있을_때_동시에_두_번_와도_작업은_하나_같은_jobId() throws Exception {
        long questionId = sourceQuestion(1);
        UUID finished = service.submit(MEMBER, experiment, questionId).jobId();
        waitUntilFinished(questionId);

        List<RevisionJobResponse> responses = submitTwiceAtOnce(questionId);

        assertSameSingleJob(questionId, responses);
        assertThat(responses.getFirst().jobId()).isNotEqualTo(finished);
    }

    @Test
    void validatesAuthOwnershipCompletedExperimentAndRequest() throws Exception {
        String body = "{\"items\":[{\"questionId\":5}]}";
        mockMvc.perform(post(bulkPath(experiment))
                        .header("Authorization", "invalid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(bulkPath(experiment))
                        .header("Authorization", "Bearer mock-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isNotFound());
        jdbc.update("UPDATE experiments SET status = 'RUNNING' WHERE id = ?", experiment);
        try {
            mockMvc.perform(post(bulkPath(experiment))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("REPORT_NOT_READY"));
        } finally {
            jdbc.update("UPDATE experiments SET status = 'COMPLETED' WHERE id = ?", experiment);
        }
        for (String invalid : List.of(
                "{}",
                "{\"items\":[]}",
                "{\"items\":[null]}",
                "{\"items\":[{\"questionId\":0}]}",
                "{\"items\":[{\"questionId\":5,\"failedJobId\":\"invalid\"}]}",
                "{\"items\":[{\"questionId\":5},{\"questionId\":5,\"failedJobId\":\"00000000-0000-0000-0000-000000000001\"}]}")) {
            mockMvc.perform(post(bulkPath(experiment))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(invalid))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        }
        assertThat(jobs.states(experiment)).isEmpty();
    }

    @Test
    void mixedAdmissionDeduplicatesAndKeepsCommittedWorkWhenAnotherInsertFails() throws Exception {
        long eligible = sourceQuestion(0);
        long broken = sourceQuestion(1);
        doThrow(new DataAccessResourceFailureException("test"))
                .when(jobs)
                .insert(any(), eq(experiment), eq(broken), eq(MEMBER));
        var result = postBulk(("""
                {"items":[{"questionId":%d},{"questionId":1},{"questionId":%d},{"questionId":%d}]}
                """).formatted(broken, eligible, eligible));
        assertThat(result.size()).isEqualTo(3);
        assertThat(result.at("/0/errorCode").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(result.at("/1/errorCode").asText()).isEqualTo("NOT_FOUND");
        assertThat(result.at("/2/outcome").asText()).isEqualTo("ACCEPTED");
        assertThat(result.at("/2/status").asText()).isEqualTo("PENDING");
        assertThat(jobs.status(experiment, eligible))
                .get()
                .extracting(j -> j.jobId().toString())
                .isEqualTo(result.at("/2/jobId").asText());
        waitUntilFinished(eligible);
        assertThat(bulk(eligible, null).outcome()).isEqualTo(RevisionBulkResponse.Outcome.ALREADY_SUGGESTED);
    }

    @Test
    void bulkAllowsGoodAccuracyAndSkipsActiveAndMissingSources() {
        long good = 2L;
        var listed = service.list(MEMBER, 1L).questions().stream()
                .filter(q -> q.questionId() == good)
                .findFirst()
                .orElseThrow();
        assertThat(listed.needsRevision()).isFalse();
        // 검수 1의 예전 실험에 #129 상품설명서 발췌를 추가한다.
        jdbc.update(
                "INSERT INTO question_evidences (id, question_id, evidence_text) VALUES (9999, ?, ?)",
                good,
                "[상품설명서 근거] 면역력 강화 치료는 암 주요치료에 포함되지 않습니다.");
        try {
            var accepted = service.submitBulk(
                    MEMBER, 1L, new RevisionBulkRequest(List.of(new RevisionBulkRequest.Item(good, null))));
            assertThat(accepted.items().getFirst().outcome()).isEqualTo(RevisionBulkResponse.Outcome.ACCEPTED);
            waitForJob(1L, good, RevisionJobState.SUCCEEDED);
        } finally {
            jdbc.update("DELETE FROM question_evidences WHERE id = 9999");
        }

        long active = sourceQuestion(0);
        UUID pending = UUID.randomUUID();
        jobs.insert(pending, experiment, active, MEMBER);
        var already = bulk(active, null);
        assertThat(already.outcome()).isEqualTo(RevisionBulkResponse.Outcome.ALREADY_RUNNING);
        assertThat(already.jobId()).isEqualTo(pending);

        long noSource = sourceQuestion(1);
        String phrases = jdbc.queryForObject("SELECT key_phrases FROM questions WHERE id = ?", String.class, noSource);
        jdbc.update("UPDATE questions SET key_phrases = NULL WHERE id = ?", noSource);
        try {
            assertThat(bulk(noSource, null).outcome()).isEqualTo(RevisionBulkResponse.Outcome.NO_SOURCE);
            assertThat(jobs.status(experiment, noSource)).isEmpty();
        } finally {
            jdbc.update("UPDATE questions SET key_phrases = ? WHERE id = ?", phrases, noSource);
        }
    }

    @Test
    void replayDoesNotRetryFailedJobAndAnExplicitRetryConsumesOnlyItsObservedFailure() throws Exception {
        long questionId = sourceQuestion(0);
        doThrow(new BusinessException(ErrorCode.AI_CALL_FAILED))
                .when(revisionAi)
                .suggest(any(), any());
        var first = bulk(questionId, null);
        assertThat(first.outcome()).isEqualTo(RevisionBulkResponse.Outcome.ACCEPTED);
        waitForJob(experiment, questionId, RevisionJobState.FAILED);
        var initialReplay = bulk(questionId, null);
        assertThat(initialReplay.outcome()).isEqualTo(RevisionBulkResponse.Outcome.RETRY_REQUIRED);
        assertThat(initialReplay.jobId()).isEqualTo(first.jobId());
        mockMvc.perform(get("/api/v1/experiments/" + experiment + "/questions/" + questionId + "/revision"))
                .andExpect(
                        jsonPath("$.data.generation.jobId").value(first.jobId().toString()))
                .andExpect(jsonPath("$.data.generation.status").value("FAILED"))
                .andExpect(jsonPath("$.data.generation.failureCode").value("AI_CALL_FAILED"))
                .andExpect(jsonPath("$.data.suggestion").doesNotExist());
        assertThat(bulk(questionId, UUID.randomUUID()).outcome()).isEqualTo(RevisionBulkResponse.Outcome.STALE_RETRY);
        var retried = bulk(questionId, first.jobId());
        assertThat(retried.outcome()).isEqualTo(RevisionBulkResponse.Outcome.ACCEPTED);
        assertThat(retried.jobId()).isNotEqualTo(first.jobId());
        waitForJob(experiment, questionId, RevisionJobState.FAILED);
        var replay = bulk(questionId, first.jobId());
        assertThat(replay.outcome()).isEqualTo(RevisionBulkResponse.Outcome.STALE_RETRY);
        assertThat(replay.jobId()).isEqualTo(retried.jobId());
        assertThat(bulk(questionId, null).jobId()).isEqualTo(retried.jobId());
    }

    @Test
    void bulkSeesProposalWhenSingleFinishesWhileBulkWaitsForAdmission() throws Exception {
        long questionId = sourceQuestion(0);
        var result = raceWithTerminalJob(
                questionId,
                () -> bulk(questionId, null),
                () -> service.submit(MEMBER, experiment, questionId).jobId());
        assertThat(result.outcome()).isEqualTo(RevisionBulkResponse.Outcome.ALREADY_SUGGESTED);
    }

    @Test
    void singleCoalescesWithBulkThatFinishesDuringAdmissionButLaterSingleRegenerates() throws Exception {
        long questionId = sourceQuestion(0);
        UUID original = UUID.randomUUID();
        jobs.insert(original, experiment, questionId, MEMBER);
        jobs.failRunning(original, "AI_CALL_FAILED");
        var single = raceWithTerminalJob(
                questionId,
                () -> service.submit(MEMBER, experiment, questionId),
                () -> bulk(questionId, original).jobId());
        assertThat(single.jobId()).isNotEqualTo(original);
        assertThat(single.status()).isEqualTo(RevisionJobState.SUCCEEDED);
        var later = service.submit(MEMBER, experiment, questionId);
        assertThat(later.jobId()).isNotEqualTo(single.jobId());
        waitUntilFinished(questionId);
    }

    @Test
    void detailIncludesProposalWhenWorkerCommitsBeforeStatusRead() {
        long questionId = sourceQuestion(0);
        UUID jobId = UUID.randomUUID();
        jobs.insert(jobId, experiment, questionId, MEMBER);
        doAnswer(invocation -> {
                    runner.run(jobId);
                    return invocation.callRealMethod();
                })
                .when(jobs)
                .status(experiment, questionId);

        var detail = service.detail(MEMBER, experiment, questionId);
        assertThat(detail.generation().status()).isEqualTo(RevisionJobState.SUCCEEDED);
        assertThat(detail.suggestion()).isNotNull();
    }

    private RevisionBulkResponse.Item bulk(long questionId, UUID failedJobId) {
        return service.submitBulk(
                        MEMBER,
                        experiment,
                        new RevisionBulkRequest(List.of(new RevisionBulkRequest.Item(questionId, failedJobId))))
                .items()
                .getFirst();
    }

    private JsonNode postBulk(String body) throws Exception {
        return objectMapper
                .readTree(mockMvc.perform(post(bulkPath(experiment))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isAccepted())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .at("/data/items");
    }

    private static String bulkPath(long experimentId) {
        return "/api/v1/experiments/" + experimentId + "/revisions/bulk";
    }

    private <T> T raceWithTerminalJob(long questionId, Callable<T> waiting, Callable<UUID> winner) throws Exception {
        var blocked = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        doAnswer(invocation -> {
                    if (Thread.currentThread().getName().equals("waiting-admission")) {
                        blocked.countDown();
                        assertThat(proceed.await(10, TimeUnit.SECONDS)).isTrue();
                    }
                    return invocation.callRealMethod();
                })
                .when(jobs)
                .lockQuestion(questionId);
        try (var pool = Executors.newSingleThreadExecutor(task -> new Thread(task, "waiting-admission"))) {
            var response = pool.submit(waiting);
            try {
                assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue();
                UUID winningJob = winner.call();
                waitUntilFinished(questionId);
                proceed.countDown();
                var result = response.get(10, TimeUnit.SECONDS);
                assertThat(jobs.status(experiment, questionId))
                        .get()
                        .extracting(RevisionJobs.Status::jobId)
                        .isEqualTo(winningJob);
                return result;
            } finally {
                proceed.countDown();
            }
        }
    }

    /** 두 요청이 동일한 상태를 읽을 때까지 잠금 진입을 기다린다. */
    private List<RevisionJobResponse> submitTwiceAtOnce(long questionId) throws Exception {
        var barrier = new CyclicBarrier(2);
        var armed = new AtomicBoolean(true);
        doAnswer(invocation -> {
                    Object result = invocation.callRealMethod();
                    if (armed.get() && Thread.currentThread().getName().startsWith("race-")) {
                        barrier.await(10, TimeUnit.SECONDS);
                        armed.set(false);
                    }
                    return result;
                })
                .when(jobs)
                .status(experiment, questionId);
        var pool = Executors.newFixedThreadPool(2, task -> {
            var thread = new Thread(task);
            thread.setName("race-" + thread.threadId());
            return thread;
        });
        try {
            Future<RevisionJobResponse> first = pool.submit(() -> service.submit(MEMBER, experiment, questionId));
            Future<RevisionJobResponse> second = pool.submit(() -> service.submit(MEMBER, experiment, questionId));
            return List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertSameSingleJob(long questionId, List<RevisionJobResponse> responses) {
        assertThat(responses)
                .extracting(RevisionJobResponse::jobId)
                .containsOnly(responses.getFirst().jobId());
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM revision_suggestion_jobs WHERE experiment_id = ? AND question_id = ?",
                        Integer.class,
                        experiment,
                        questionId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT id FROM revision_suggestion_jobs WHERE experiment_id = ? AND question_id = ?",
                        UUID.class,
                        experiment,
                        questionId))
                .isEqualTo(responses.getFirst().jobId());
        waitUntilFinished(questionId);
    }

    private long sourceQuestion(int index) {
        List<RevisionListResponse.Item> usable = service.list(MEMBER, experiment).questions().stream()
                .filter(RevisionListResponse.Item::sourceAvailable)
                .toList();
        assertThat(usable).as("검수 3 실험에 근거 문장이 있는 문항이 2개 이상 있어야 한다").hasSizeGreaterThan(index);
        return usable.get(index).questionId();
    }

    private void waitUntilFinished(long questionId) {
        waitForJob(experiment, questionId, RevisionJobState.SUCCEEDED);
    }

    private void waitForJob(long experimentId, long questionId, RevisionJobState expected) {
        for (int i = 0; i < 200; i++) {
            var state = jobs.status(experimentId, questionId).orElseThrow().state();
            if (!state.active()) {
                assertThat(state).isEqualTo(expected);
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("revision job did not finish");
    }
}
