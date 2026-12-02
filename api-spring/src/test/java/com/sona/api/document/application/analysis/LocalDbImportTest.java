package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** --import-to-local-db: 지금 있는 칸만으로 검수·문서·조항·문항·보기·근거를 넣는지 (테스트 DB 에서, 넣은 뒤 지움) */
@SpringBootTest
@ActiveProfiles("test")
class LocalDbImportTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Value("${spring.datasource.url}")
    private String url;

    @Value("${spring.datasource.username}")
    private String username;

    @Value("${spring.datasource.password}")
    private String password;

    @Test
    void 최종_문항을_검수_하나로_넣고_칸_없는_값은_넣지_않는다() {
        Long memberId = jdbc.queryForObject(
                "INSERT INTO members (employee_number, name, password_hash) VALUES ('99990001', '측정', '-') RETURNING id",
                Long.class);
        Map<String, Object> finalJson = Map.of(
                "readingText",
                List.of(
                        Map.of("title", "1. 특이사항", "start_page", 2, "end_page", 3, "content", "1. 특이사항\n가입 나이"),
                        Map.of("title", "-. 무배당A특약", "start_page", 5, "end_page", 5, "content", "-. 무배당A특약\n1회당")),
                "questions",
                List.of(Map.of(
                        "question_text", "수술 몇 회까지?",
                        "generation_reason", "정답 이유",
                        "key_phrases", "1회당",
                        "options",
                                List.of(
                                        Map.of(
                                                "option_key",
                                                "A",
                                                "option_text",
                                                "2회",
                                                "is_correct",
                                                false,
                                                "is_critical",
                                                true),
                                        Map.of(
                                                "option_key",
                                                "B",
                                                "option_text",
                                                "1회",
                                                "is_correct",
                                                true,
                                                "is_critical",
                                                false),
                                        Map.of(
                                                "option_key",
                                                "C",
                                                "option_text",
                                                "3회",
                                                "is_correct",
                                                false,
                                                "is_critical",
                                                false)),
                        "evidences",
                                List.of(
                                        Map.of("source_page", 5, "evidence_text", "[상품설명서 근거]\n1회당"),
                                        Map.of("case_key", "Cnone")))));
        long reviewId = 0;
        try {
            // 테스트 DB 는 localhost:5432 가 아닐 수 있어(임시 컨테이너 55432) 검사 없이 연결 객체를 직접 넘긴다.
            // 실제 도구 경로(run(env, ...))의 거부 검사는 SectionReviewTest 에서 확인
            reviewId = ReviewBench.LocalDbImport.run(
                    new org.springframework.jdbc.datasource.DriverManagerDataSource(url, username, password),
                    "test",
                    finalJson,
                    new PrintStream(new ByteArrayOutputStream()));

            assertThat(jdbc.queryForMap("SELECT status, current_step FROM reviews WHERE id = ?", reviewId))
                    .containsEntry("status", "IN_PROGRESS")
                    .containsEntry("current_step", "PERSONA_SELECT");
            assertThat(jdbc.queryForList(
                            "SELECT c.content, c.start_page FROM clauses c JOIN documents d ON d.id = c.document_id"
                                    + " WHERE d.review_id = ? AND d.document_type = 'PRODUCT_GUIDE' ORDER BY c.sequence",
                            reviewId))
                    .extracting(r -> r.get("start_page"))
                    .containsExactly(2, 5);
            var question = jdbc.queryForMap(
                    "SELECT id, status, reference_answer, key_phrases FROM questions WHERE review_id = ?", reviewId);
            assertThat(question).containsEntry("status", "APPROVED").containsEntry("key_phrases", "1회당");
            assertThat(question.get("reference_answer")).isNull();
            assertThat(jdbc.queryForList(
                            "SELECT option_key, is_correct, is_critical FROM question_options WHERE question_id = ? ORDER BY option_key",
                            question.get("id")))
                    .extracting(r -> r.get("is_correct"))
                    .containsExactly(false, true, false);
            // 사례가 로컬 DB 에 없으면 사례 근거는 건너뛰고 설명서 근거만 남는다
            assertThat(jdbc.queryForList(
                            "SELECT source_page FROM question_evidences WHERE question_id = ?", question.get("id")))
                    .extracting(r -> r.get("source_page"))
                    .containsExactly(5);
        } finally {
            jdbc.update("DELETE FROM reviews WHERE id = ?", reviewId);
            jdbc.update("DELETE FROM members WHERE id = ?", memberId);
        }
    }
}
