package com.sona.api.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.Clause;
import com.sona.api.document.domain.ClauseRepository;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockPart;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 이슈 #90: 페르소나가 읽을 설명서 글 만들기 + 10 수정본 등록 → 재실험.
 * mock 프로필에 메모리 문서 저장소를 붙여, S3 대신 이 저장소의 PDF 로 글을 만든다.
 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=jdbc:h2:mem:sona-revised;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
            "sona.experiment.guide-chars=70"
        })
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RevisedDocumentFlowTest {

    /** 메모리 문서 저장소의 내용 (키 → PDF) */
    static final Map<String, byte[]> OBJECTS = new ConcurrentHashMap<>();

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ClauseRepository clauses;

    @Test
    void 첫_실험_뒤_수정본을_올리면_같은_쪽으로_재실험한다() throws Exception {
        // 첫 실험 전에는 수정본을 올릴 수 없다
        upload(3, "PRODUCT_GUIDE", pdf("revised"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_STATUS"));

        mockMvc.perform(put("/api/v1/reviews/3/personas")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"personaIds\":[1,2]}"))
                .andExpect(status().isOk());
        long first = experimentId(start(3, "INITIAL", null).andExpect(status().isAccepted()));
        assertThat(waitUntilDone(first)).isEqualTo("COMPLETED");

        // 상품설명서만, PDF 만 받는다
        upload(3, "TERMS", pdf("revised"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ONLY_PRODUCT_GUIDE_ALLOWED"));
        upload(3, "PRODUCT_GUIDE", "not a pdf".getBytes())
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("INVALID_FILE_TYPE"));

        // 재실험 기준이 될 수 없는 실험을 주면 문서를 저장하기 전에 거절한다. 실패한 재실험 때문에 버전이 쌓이지 않게 (이슈 #215)
        mockMvc.perform(multipart("/api/v1/reviews/3/documents")
                        .part(
                                new MockPart("documentType", "PRODUCT_GUIDE".getBytes(StandardCharsets.UTF_8)),
                                new MockPart("parentExperimentId", "999999".getBytes(StandardCharsets.UTF_8)),
                                new MockPart("files", "상품설명서_v2.pdf", pdf("revised"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_PARENT_EXPERIMENT"));

        mockMvc.perform(multipart("/api/v1/reviews/3/documents")
                        .part(
                                new MockPart("documentType", "PRODUCT_GUIDE".getBytes(StandardCharsets.UTF_8)),
                                new MockPart(
                                        "parentExperimentId",
                                        String.valueOf(first).getBytes(StandardCharsets.UTF_8)),
                                new MockPart("files", "상품설명서_v2.pdf", pdf("revised"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.reviewId").value(3))
                .andExpect(jsonPath("$.data.documentType").value("PRODUCT_GUIDE"))
                .andExpect(jsonPath("$.data.version").value(2))
                .andExpect(jsonPath("$.data.currentStep").value("REUPLOAD"));

        long rerun = experimentId(start(3, "RERUN", first)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.documentVersion").value(2)));
        assertThat(waitUntilDone(rerun)).isEqualTo("COMPLETED");

        // V1 조항이 있던 쪽(2·3·4)과 같은 쪽을 새 PDF 에서 뽑았다
        Long v2 = jdbc.queryForObject(
                "SELECT id FROM documents WHERE review_id = 3 AND document_type = 'PRODUCT_GUIDE' AND version = 2",
                Long.class);
        List<Clause> saved = clauses.findByDocumentIdOrderBySequenceAsc(v2);
        assertThat(saved).extracting(Clause::getStartPage).containsExactly(2, 3, 4);
        assertThat(saved.get(0).getContent()).startsWith("Page 2 revised");

        // 재실험은 첫 실험 용어 목록을 그대로 쓰고, 두 실험 모두 구간 메모를 남긴다 (바뀌지 않은 구간은 다시 쓰려고)
        String sql = "SELECT hard_terms FROM experiments WHERE id = ?";
        assertThat(jdbc.queryForObject(sql, String.class, rerun))
                .isNotNull()
                .isEqualTo(jdbc.queryForObject(sql, String.class, first));
        String parts = "SELECT COUNT(*) FROM reading_memo_parts WHERE experiment_id = ?";
        assertThat(jdbc.queryForObject(parts, Integer.class, first)).isPositive();
        assertThat(jdbc.queryForObject(parts, Integer.class, rerun)).isPositive();
        // 답할 때 본 메모 줄 번호를 남긴다 (모의 AI 는 첫 줄). 재실험에서 답을 다시 쓰면 줄 번호도 함께
        assertThat(jdbc.queryForList(
                        "SELECT DISTINCT memo_lines FROM experiment_responses WHERE experiment_id IN (?, ?)",
                        String.class,
                        first,
                        rerun))
                .containsExactly("1");

        // 13 전후 비교: V1 → V2 응답 분포와 문항별 오답률
        String compare =
                "/api/v1/reviews/3/experiments/compare?baselineExperimentId=" + first + "&targetExperimentId=" + rerun;
        mockMvc.perform(get(compare))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewId").value(3))
                .andExpect(jsonPath("$.data.baseline.experimentId").value(first))
                .andExpect(jsonPath("$.data.baseline.roundNumber").value(1))
                .andExpect(jsonPath("$.data.baseline.documentVersion").value(1))
                .andExpect(jsonPath("$.data.target.roundNumber").value(2))
                .andExpect(jsonPath("$.data.target.documentVersion").value(2))
                .andExpect(jsonPath("$.data.baseline.responseCount").value(0))
                .andExpect(jsonPath("$.data.rows").isEmpty());

        String changed = "호르몬 관련 치료제를 쓰는 치료는 암 주요치료 보장에서 제외합니다.";
        String unchanged = "갱신할 때 나이가 늘고 보험요율이 바뀌어 보험료가 인상될 수 있습니다.";
        jdbc.update("UPDATE clauses SET content = ? WHERE document_id = ? AND start_page = 3", changed, v2);
        jdbc.update("UPDATE clauses SET content = ? WHERE document_id = ? AND start_page = 4", unchanged, v2);
        String insertSuggestion = "INSERT INTO revision_suggestions "
                + "(document_id, question_id, experiment_id, source_page, original_text, suggested_text, revision_reason) "
                + "VALUES (7, ?, ?, ?, ?, ?, '테스트 제안')";
        jdbc.update(insertSuggestion, 6, first, 3, "호르몬 관련 치료제를 쓰는 치료는 암 주요치료에서 제외합니다.", changed);
        jdbc.update(insertSuggestion, 7, first, 4, unchanged, "나이와 요율에 따라 보험료가 오를 수 있습니다.");
        mockMvc.perform(get(compare))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.baseline.responseCount").value(4))
                .andExpect(jsonPath("$.data.target.responseCount").value(4))
                // 제안 받은 두 문항을 모두 보이고, 수정본에서 실제로 바뀌었는지 함께 준다 (이슈 #213)
                .andExpect(jsonPath("$.data.rows.length()").value(2))
                .andExpect(jsonPath("$.data.rows[0].number").value(2))
                .andExpect(jsonPath("$.data.rows[0].revised").value(true))
                .andExpect(jsonPath("$.data.rows[0].after").value(org.hamcrest.Matchers.containsString(changed)))
                .andExpect(jsonPath("$.data.rows[0].result.metric").value("오답률"))
                .andExpect(jsonPath("$.data.rows[1].revised").value(false));
        // 회차가 거꾸로이거나 같은 실험이면 비교하지 않는다
        mockMvc.perform(get("/api/v1/reviews/3/experiments/compare?baselineExperimentId=" + rerun
                        + "&targetExperimentId=" + first))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        mockMvc.perform(get("/api/v1/reviews/3/experiments/compare?baselineExperimentId=" + first
                        + "&targetExperimentId=" + first))
                .andExpect(status().isBadRequest());
        // 다른 검수의 실험은 찾을 수 없다
        mockMvc.perform(get("/api/v1/reviews/1/experiments/compare?baselineExperimentId=1&targetExperimentId=" + rerun))
                .andExpect(status().isNotFound());

        // 같은 문서로 또 재실험하려면 새 수정본이 필요하다
        start(3, "RERUN", rerun)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NEW_DOCUMENT_REQUIRED"));
    }

    @Test
    void 첫_버전은_근거_쪽과_가까운_쪽을_분량까지_읽힌다() throws Exception {
        // 글이 없는 설명서 V1, 근거가 3쪽에 있는 승인 문항 하나
        OBJECTS.put("test/60/guide.pdf", pdf("original"));
        jdbc.update("INSERT INTO reviews (id, member_id, title, status, current_step) "
                + "VALUES (60, 1, 'evidence', 'IN_PROGRESS', 'PERSONA_SELECT')");
        jdbc.update("INSERT INTO documents (id, review_id, document_type, version, original_filename, s3_path) "
                + "VALUES (60, 60, 'PRODUCT_GUIDE', 1, 'guide.pdf', 'test/60/guide.pdf')");
        jdbc.update("INSERT INTO questions (id, review_id, source_type, question_text, status, approved_at) "
                + "VALUES (60, 60, 'CASE_BASED', 'How many days?', 'APPROVED', now())");
        for (String[] o : new String[][] {{"A", "30", "true"}, {"B", "60", "false"}, {"C", "90", "false"}}) {
            jdbc.update(
                    "INSERT INTO question_options (question_id, option_key, option_text, is_correct) VALUES (60, ?, ?, ?)",
                    o[0],
                    o[1],
                    Boolean.parseBoolean(o[2]));
        }
        jdbc.update("INSERT INTO question_evidences (question_id, source_page, evidence_text) "
                + "VALUES (60, 3, '[상품설명서 근거]\nPage 3 original')");
        jdbc.update("INSERT INTO question_evidences (question_id, source_page, evidence_text) "
                + "VALUES (60, 5, '[약관 근거] 제1조\nterms page 5')");
        jdbc.update("INSERT INTO review_personas (review_id, persona_id) VALUES (60, 1)");

        long id = experimentId(start(60, "INITIAL", null).andExpect(status().isAccepted()));

        // 쪽마다 30자, 한도 70자: 근거 3쪽 + 바로 앞 2쪽까지 (4쪽은 넘친다). 약관 근거 쪽(5)은 보지 않는다
        List<Clause> saved = clauses.findByDocumentIdOrderBySequenceAsc(60L);
        assertThat(saved).extracting(Clause::getStartPage).containsExactly(2, 3);
        assertThat(saved).extracting(Clause::getClauseNumber).containsExactly("p2", "p3");
        assertThat(saved.get(1).getContent()).isEqualTo("Page 3 original" + "x".repeat(15));
        assertThat(waitUntilDone(id)).isEqualTo("COMPLETED");
    }

    private ResultActions upload(long reviewId, String documentType, byte[] content) throws Exception {
        // 브라우저 FormData 처럼 documentType 은 파일 이름 없는 파트, files 는 PDF 파트
        return mockMvc.perform(multipart("/api/v1/reviews/" + reviewId + "/documents")
                .part(
                        new MockPart("documentType", documentType.getBytes(StandardCharsets.UTF_8)),
                        new MockPart("files", "상품설명서_v2.pdf", content)));
    }

    private ResultActions start(long reviewId, String type, Long parent) throws Exception {
        return mockMvc.perform(post("/api/v1/reviews/" + reviewId + "/experiments")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"experimentType\":\"" + type + "\",\"parentExperimentId\":" + parent + "}"));
    }

    private long experimentId(ResultActions result) throws Exception {
        return objectMapper
                .readTree(result.andReturn().getResponse().getContentAsString())
                .at("/data/experimentId")
                .asLong();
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

    /** 5쪽, 쪽마다 "Page N {label}" 를 x 로 채워 30자 */
    private static byte[] pdf(String label) throws IOException {
        try (var document = new PDDocument();
                var output = new ByteArrayOutputStream()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int n = 1; n <= 5; n++) {
                var page = new PDPage();
                document.addPage(page);
                String head = "Page " + n + " " + label;
                try (var content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(font, 12);
                    content.newLineAtOffset(72, 700);
                    content.showText(head + "x".repeat(30 - head.length()));
                    content.endText();
                }
            }
            document.save(output);
            return output.toByteArray();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StorageConfiguration {

        @Bean
        DocumentStorage memoryStorage() {
            return new DocumentStorage() {
                @Override
                public void put(String key, long contentLength, String uploadMarker, UploadSource source)
                        throws StorageException {
                    try (InputStream input = source.open()) {
                        OBJECTS.put(key, input.readAllBytes());
                    } catch (IOException failure) {
                        throw new StorageException(FailureReason.FAILED, failure);
                    }
                }

                @Override
                public Optional<InputStream> get(String key) {
                    return Optional.ofNullable(OBJECTS.get(key)).map(ByteArrayInputStream::new);
                }

                @Override
                public Optional<Metadata> head(String key) {
                    return Optional.ofNullable(OBJECTS.get(key))
                            .map(bytes -> new Metadata(bytes.length, Optional.empty()));
                }

                @Override
                public void delete(String key) {
                    OBJECTS.remove(key);
                }
            };
        }
    }
}
