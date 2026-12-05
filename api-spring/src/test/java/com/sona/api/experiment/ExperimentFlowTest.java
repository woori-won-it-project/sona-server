package com.sona.api.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 기능 7 흐름: 페르소나 선택 → 실험 시작(202) → 완료 → 응답 조회 → 잠금.
 * mock 프로필이라 AI 는 MockPersonaAi (실제 호출 없음). 검수 3 (mock/data.sql) 을 쓴다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExperimentFlowTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void 페르소나_선택부터_실험_완료까지() throws Exception {
        // 페르소나를 고르기 전에는 실험을 시작할 수 없다
        startInitial(3)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PERSONA_NOT_SELECTED"));

        // 페르소나 목록: 새 속성이 보이고 prompt 는 안 보인다
        mockMvc.perform(get("/api/v1/personas"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].ageGroup").value("SIXTIES"))
                .andExpect(jsonPath("$.data[0].infoPath").value("AGENT_TALK"))
                .andExpect(jsonPath("$.data[0].prompt").doesNotExist());

        // 설계사 설명(1), 설명서 직접 - 용어 이해 하(2)·중(6)·상(10)
        mockMvc.perform(put("/api/v1/reviews/3/personas")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"personaIds\":[1,2,6,10]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.selectedCount").value(4));

        String body = startInitial(3)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.totalResponses").value(12))
                .andReturn()
                .getResponse()
                .getContentAsString();
        long experimentId = objectMapper.readTree(body).at("/data/experimentId").asLong();

        assertThat(waitUntilDone(experimentId)).isEqualTo("COMPLETED");

        // 진행 화면용 (이슈 #151): 선택한 4명과 풀이를 마친 4명, 응답 12/12
        mockMvc.perform(get("/api/v1/experiments/" + experimentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.personaIds.length()").value(4))
                .andExpect(jsonPath("$.data.completedPersonaIds.length()").value(4))
                .andExpect(jsonPath("$.data.completedResponses").value(12))
                .andExpect(jsonPath("$.data.totalResponses").value(12));

        // 응답: 4명 x 3문항, 모두 3지선다 보기를 골랐고 채점됐다
        JsonNode data = objectMapper
                .readTree(mockMvc.perform(get("/api/v1/experiments/" + experimentId + "/responses"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .get("data");
        assertThat(data).hasSize(4);
        for (JsonNode persona : data) {
            assertThat(persona.get("readingMemo").asText()).isNotBlank();
            assertThat(persona.get("responses")).hasSize(3);
            for (JsonNode r : persona.get("responses")) {
                assertThat(r.get("selectedOption").asText()).isIn("A", "B", "C");
                assertThat(r.get("selectedOptionText").asText()).isNotBlank();
                assertThat(r.get("gradingResult").asText()).isIn("CORRECT", "INCORRECT");
            }
        }

        // 분석 리포트 (이슈 #50): 요약 · 문항(Q1~Q3 순서) · 페르소나가 한 응답에 온다
        JsonNode report = objectMapper
                .readTree(mockMvc.perform(get("/api/v1/experiments/" + experimentId + "/report"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .get("data");
        assertThat(report.at("/summary/personaCount").asInt()).isEqualTo(4);
        assertThat(report.at("/summary/questionCount").asInt()).isEqualTo(3);
        assertThat(report.get("questions")).hasSize(3);
        for (int i = 0; i < 3; i++) {
            JsonNode q = report.get("questions").get(i);
            assertThat(q.get("number").asInt()).isEqualTo(i + 1);
            assertThat(q.get("options")).hasSize(3);
            int picked = 0;
            for (JsonNode o : q.get("options")) {
                picked += o.get("count").asInt();
            }
            assertThat(picked).isEqualTo(4);
            assertThat(q.get("correctCount").asInt()
                            + q.get("wrongCount").asInt()
                            + q.get("criticalCount").asInt()
                            + q.get("undeterminedCount").asInt())
                    .isEqualTo(4);
            assertThat(q.get("level").asText()).isIn("RISK", "CAUTION", "GOOD");
        }
        assertThat(report.get("personas")).hasSize(4);
        for (JsonNode p : report.get("personas")) {
            assertThat(p.get("answers")).hasSize(3);
            for (JsonNode answer : p.get("answers")) {
                assertThat(answer.get("reason").asText()).startsWith("(모의 응답)");
            }
            assertThat(p.at("/memo/text").asText()).isNotBlank();
            // 새로 저장하는 읽기 결과
            assertThat(p.at("/memo/budget").isNumber()).isTrue();
            assertThat(p.at("/memo/totalSentences").asInt()).isPositive();
            for (JsonNode a : p.get("answers")) {
                assertThat(a.get("cause").asText())
                        .isIn(
                                "NOT_SEEN",
                                "NOT_REMEMBERED",
                                "REMEMBERED_BUT_WRONG",
                                "CORRECT_FROM_MEMO",
                                "CORRECT_WITHOUT_MEMO",
                                "UNKNOWN");
            }
        }

        revisionSuggestions(experimentId);

        // 실험 목록에 오해율이 나온다
        mockMvc.perform(get("/api/v1/reviews/3/experiments"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].experimentId").value(experimentId))
                .andExpect(jsonPath("$.data[0].documentVersion").value(1))
                .andExpect(jsonPath("$.data[0].misunderstandingRate").isNumber());

        // 첫 실험 뒤에는 페르소나를 바꿀 수 없고, 첫 실험을 또 할 수 없다
        mockMvc.perform(put("/api/v1/reviews/3/personas")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"personaIds\":[1]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        startInitial(3)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INITIAL_EXPERIMENT_EXISTS"));
    }

    @Test
    void 없는_실험의_리포트는_404() throws Exception {
        mockMvc.perform(get("/api/v1/experiments/999/report"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mockMvc.perform(get("/api/v1/experiments/999/revisions"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    /** 09 수정 제안 (이슈 #56, 비동기 #114): 목록 → 만들기(202) → 폴링 → 조회 → 다시 만들기. mock 이라 AI 는 MockRevisionAi */
    private void revisionSuggestions(long experimentId) throws Exception {
        String base = "/api/v1/experiments/" + experimentId;
        JsonNode list = objectMapper
                .readTree(mockMvc.perform(get(base + "/revisions"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .get("data");
        assertThat(list.get("personaCount").asInt()).isEqualTo(4);
        assertThat(list.get("questions")).hasSize(3);

        int made = 0;
        for (JsonNode q : list.get("questions")) {
            assertThat(q.get("suggested").asBoolean()).isFalse();
            assertThat(q.get("generationStatus").isNull()).isTrue();
            long questionId = q.get("questionId").asLong();
            String path = base + "/questions/" + questionId + "/revision";
            if (!q.get("sourceAvailable").asBoolean()) {
                // 바로 알 수 있는 오류는 접수하지 않고 동기로 거절한다
                mockMvc.perform(post(path))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("REVISION_SOURCE_UNAVAILABLE"));
                continue;
            }
            // 만들기 전: 근거 문장은 있고 제안·작업은 없다
            mockMvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.source.text").isNotEmpty())
                    .andExpect(jsonPath("$.data.suggestion").doesNotExist())
                    .andExpect(jsonPath("$.data.generation").doesNotExist());

            String firstJob = accepted(path);
            JsonNode made1 = waitForRevision(path, firstJob).get("suggestion");
            assertThat(made1.get("text").asText()).isNotBlank();
            assertThat(made1.get("originalText").asText()).isNotBlank();
            assertThat(made1.get("changeType").asText()).isIn("UNHIDE", "SPLIT", "REWORD");
            assertThat(made1.get("changes")).isNotEmpty();

            // 다시 만들면 새 작업, 같은 제안 행을 바꾼다 (실험 x 질문에 하나)
            String secondJob = accepted(path);
            assertThat(secondJob).isNotEqualTo(firstJob);
            JsonNode again = waitForRevision(path, secondJob);
            assertThat(again.at("/suggestion/suggestionId").asLong())
                    .isEqualTo(made1.get("suggestionId").asLong());

            // 진행 중 작업이 있으면 (버튼 두 번, 이슈 #98) 새로 넣지 않고 그 작업을 돌려준다
            String running = UUID.randomUUID().toString();
            jdbc.update(
                    "UPDATE revision_suggestion_jobs SET id = ?, state = 'RUNNING', run_attempt = ?,"
                            + " lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '10' MINUTE"
                            + " WHERE experiment_id = ? AND question_id = ?",
                    UUID.fromString(running),
                    UUID.randomUUID(),
                    experimentId,
                    questionId);
            mockMvc.perform(post(path))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.data.jobId").value(running))
                    .andExpect(jsonPath("$.data.status").value("RUNNING"));
            mockMvc.perform(get(base + "/revisions"))
                    .andExpect(jsonPath("$.data.questions[?(@.questionId == " + questionId + ")].generationStatus")
                            .value("RUNNING"));
            jdbc.update(
                    "UPDATE revision_suggestion_jobs SET state = 'SUCCEEDED' WHERE id = ?", UUID.fromString(running));
            mockMvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.suggestion.suggestionId")
                            .value(made1.get("suggestionId").asLong()));
            made++;
        }
        assertThat(made).as("근거 문장이 있는 문항이 하나는 있어야 한다").isPositive();

        mockMvc.perform(get(base + "/revisions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.questions[?(@.suggested == true)]").isNotEmpty());
        mockMvc.perform(get(base + "/questions/999/revision"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mockMvc.perform(post(base + "/questions/999/revision"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    /** POST 가 202 + PENDING 작업을 주는지 보고 jobId 를 돌려준다 */
    private String accepted(String path) throws Exception {
        String body = mockMvc.perform(post(path))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.jobId").isNotEmpty())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        return objectMapper.readTree(body).at("/data/jobId").asText();
    }

    /** 상세 GET 을 폴링해 작업이 SUCCEEDED 가 되면 상세 data 를 돌려준다 */
    private JsonNode waitForRevision(String path, String jobId) throws Exception {
        JsonNode data = null;
        for (int i = 0; i < 100; i++) {
            data = objectMapper
                    .readTree(mockMvc.perform(get(path))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString())
                    .get("data");
            String status = data.at("/generation/status").asText();
            assertThat(data.at("/generation/jobId").asText()).isEqualTo(jobId);
            if (!List.of("PENDING", "QUEUED", "RUNNING").contains(status)) {
                break;
            }
            Thread.sleep(50);
        }
        assertThat(data.at("/generation/status").asText()).isEqualTo("SUCCEEDED");
        assertThat(data.at("/generation/failureCode").isNull()).isTrue();
        return data;
    }

    @Test
    void 없는_검수는_404() throws Exception {
        mockMvc.perform(get("/api/v1/reviews/999/experiments"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void 재실험인데_새_설명서가_없으면_NEW_DOCUMENT_REQUIRED() throws Exception {
        // 검수 1: 최신 설명서 V2 를 이미 실험 2 에서 썼다
        mockMvc.perform(post("/api/v1/reviews/1/experiments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"experimentType\":\"RERUN\",\"parentExperimentId\":2}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NEW_DOCUMENT_REQUIRED"));
    }

    private ResultActions startInitial(long reviewId) throws Exception {
        return mockMvc.perform(post("/api/v1/reviews/" + reviewId + "/experiments")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"experimentType\":\"INITIAL\",\"parentExperimentId\":null}"));
    }

    private String waitUntilDone(long experimentId) throws Exception {
        String status = "RUNNING";
        for (int i = 0; i < 100 && "RUNNING".equals(status); i++) {
            Thread.sleep(100);
            String body = mockMvc.perform(get("/api/v1/experiments/" + experimentId))
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            status = objectMapper.readTree(body).at("/data/status").asText();
        }
        return status;
    }
}
