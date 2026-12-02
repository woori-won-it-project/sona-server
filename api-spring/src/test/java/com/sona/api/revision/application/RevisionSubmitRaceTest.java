package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.revision.api.RevisionJobResponse;
import com.sona.api.revision.api.RevisionListResponse;
import com.sona.api.revision.domain.RevisionJobState;
import java.util.List;
import java.util.UUID;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 같은 문항으로 POST 가 동시에 두 번 오면 (버튼 두 번, 이슈 #98·#114) 작업은 하나, 둘 다 같은 jobId 를 받는다. 500·409 없음.
 * 두 요청이 모두 "진행 중 작업 없음"을 읽은 뒤에 넣도록 작업 조회에서 서로 기다리게 해 경쟁을 꼭 만든다. 끝난 작업 행이 있는 상태도 본다.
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
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private RevisionJobs jobs;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    /** 검수 3 으로 첫 실험을 돌려 완료시킨다 (테스트 클래스에서 한 번) */
    @BeforeEach
    void completedExperiment() throws Exception {
        if (experiment != 0) {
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

    /** 두 요청이 작업 조회(status)까지 와서 서로 만난 뒤 넣는다. 늦은 쪽은 유니크 제약에 걸려 다시 읽는다 */
    private List<RevisionJobResponse> submitTwiceAtOnce(long questionId) throws Exception {
        var barrier = new CyclicBarrier(2);
        var armed = new AtomicBoolean(true);
        doAnswer(invocation -> {
                    if (armed.get() && Thread.currentThread().getName().startsWith("race-")) {
                        barrier.await(10, TimeUnit.SECONDS);
                        armed.set(false);
                    }
                    return invocation.callRealMethod();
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
        for (int i = 0; i < 200; i++) {
            var state = jdbc.queryForObject(
                    "SELECT state FROM revision_suggestion_jobs WHERE experiment_id = ? AND question_id = ?",
                    String.class,
                    experiment,
                    questionId);
            if (!RevisionJobState.valueOf(state).active()) {
                assertThat(state).isEqualTo("SUCCEEDED");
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
