package com.sona.api.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 이슈 #135: section 방식 문항 → 실험 → 리포트 근거 → 09 수정 제안까지 (mock, AI 호출 없음).
 *
 * <p>section 방식이 저장하는 모양을 검수 3 에 만든다: 핵심 문구 = 상품설명서 발췌 그대로(문항마다 한 줄), 근거 = "[상품설명서 근거]" 글과 쪽,
 * documentId·clauseId 없음. 발췌는 짧지만(공백 빼고 30자 이하) 설명서 글에서는 세 줄에 걸쳐 있다. 예전에는 짧은 문구가 한 줄 안에 통째로 있어야만
 * 찾아서 리포트 근거가 null 이었다.
 */
@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:h2:mem:sona-section-evidence;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SectionEvidenceFlowTest {

    static final String QUOTE = "가입 후 1년이 지나기 전에 지급사유가 생기면 50%인 500만원";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void section_문항도_리포트_근거와_수정_제안_원문이_잡힌다() throws Exception {
        // 설명서 글: PDF 줄 단위라 발췌가 세 줄에 걸친다
        jdbc.update(
                "UPDATE clauses SET content = ? WHERE id = 5",
                "암 주요치료비는 연간 1회, 최대 10회까지 1,000만원을 지급합니다. 다만 가입 후\n" + "1년이 지나기 전에 지급사유가\n" + "생기면 50%인 500만원을 지급합니다.");
        // section 방식이 저장하는 문항 5: 보기는 문항 생성 때 만들어 두고, 핵심 문구는 발췌 그대로
        jdbc.update("UPDATE questions SET key_phrases = ? WHERE id = 5", QUOTE);
        jdbc.update(
                "INSERT INTO question_options (question_id, option_key, option_text, is_correct, is_critical) VALUES"
                        + " (5, 'A', '500만원만 받아요', TRUE, FALSE),"
                        + " (5, 'B', '1,000만원을 모두 받아요', FALSE, TRUE),"
                        + " (5, 'C', '보험금을 받을 수 없어요', FALSE, FALSE)");
        jdbc.update(
                "INSERT INTO question_evidences (question_id, clause_id, case_chunk_id, source_page, evidence_text)"
                        + " VALUES (5, NULL, NULL, 3, ?)",
                "[상품설명서 근거]\n" + QUOTE);

        mockMvc.perform(put("/api/v1/reviews/3/personas")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"personaIds\":[2,6,10]}"))
                .andExpect(status().isOk());
        long experimentId = objectMapper
                .readTree(mockMvc.perform(post("/api/v1/reviews/3/experiments")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"experimentType\":\"INITIAL\",\"parentExperimentId\":null}"))
                        .andExpect(status().isAccepted())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .at("/data/experimentId")
                .asLong();
        assertThat(waitUntilDone(experimentId)).isEqualTo("COMPLETED");

        // 리포트: 설명서 글에서 세 줄을 이어 근거 문장을 찾는다
        JsonNode question5 = null;
        for (JsonNode q :
                data("/api/v1/experiments/" + experimentId + "/report").get("questions")) {
            if (q.get("questionId").asLong() == 5) {
                question5 = q;
            }
        }
        assertThat(question5).isNotNull();
        assertThat(question5.get("evidence").isNull()).isFalse();
        assertThat(question5.at("/evidence/text").asText())
                .contains("가입 후")
                .contains("1년이 지나기 전에 지급사유가")
                .contains("50%인 500만원");
        // 페르소나 읽기도 같은 문구를 찾아 근거를 본 사람 수를 센다 (못 찾으면 null 이 아니라 0 으로 모두 NOT_SEEN)
        assertThat(question5.at("/evidence/readCount").asInt()).isPositive();

        // 09 수정 제안: 원문이 있고 만들 수 있다
        String base = "/api/v1/experiments/" + experimentId;
        JsonNode listed = null;
        for (JsonNode q : data(base + "/revisions").get("questions")) {
            if (q.get("questionId").asLong() == 5) {
                listed = q;
            }
        }
        assertThat(listed).isNotNull();
        assertThat(listed.get("sourceAvailable").asBoolean()).isTrue();

        String path = base + "/questions/5/revision";
        JsonNode before = data(path);
        assertThat(before.at("/source/text").asText()).contains("50%인 500만원");
        assertThat(before.at("/source/page").asInt()).isEqualTo(3);

        mockMvc.perform(post(path)).andExpect(status().isAccepted());
        JsonNode made = null;
        for (int i = 0; i < 100; i++) {
            made = data(path);
            if (!List.of("PENDING", "QUEUED", "RUNNING")
                    .contains(made.at("/generation/status").asText())) {
                break;
            }
            Thread.sleep(50);
        }
        assertThat(made.at("/generation/status").asText()).isEqualTo("SUCCEEDED");
        assertThat(made.at("/suggestion/text").asText()).isNotBlank();
        assertThat(made.at("/suggestion/originalText").asText()).contains("500만원");
    }

    private JsonNode data(String path) throws Exception {
        return objectMapper
                .readTree(mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .get("data");
    }

    private String waitUntilDone(long experimentId) throws Exception {
        String status = "RUNNING";
        for (int i = 0; i < 100 && "RUNNING".equals(status); i++) {
            Thread.sleep(100);
            status = data("/api/v1/experiments/" + experimentId).at("/status").asText();
        }
        return status;
    }
}
