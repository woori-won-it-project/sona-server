package com.sona.api.question;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sona.api.global.auth.AuthenticatedMockMvcTest;
import com.sona.api.question.application.QuestionApprovalService;
import com.sona.api.question.application.QuestionSelectionService;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.question.domain.QuestionStatus;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@ActiveProfiles("test")
class QuestionApprovalIntegrationTest extends AuthenticatedMockMvcTest {

    private static final String SELECTION = "/api/v1/reviews/{reviewId}/questions/selection";
    private static final String APPROVAL = "/api/v1/questions/{questionId}/approve";
    private static final String COMPLETION = "/api/v1/reviews/{reviewId}/questions/approval";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    QuestionRepository questions;

    @Autowired
    QuestionSelectionService selection;

    @Autowired
    QuestionApprovalService approval;

    @Autowired
    TransactionTemplate transaction;

    private long owner;
    private long other;
    private long review;

    @BeforeEach
    void seed() {
        owner = member();
        other = member();
        review = review(owner);
    }

    @AfterEach
    void clean() {
        jdbc.update("delete from reviews where member_id in (?, ?)", owner, other);
        jdbc.update("delete from members where id in (?, ?)", owner, other);
    }

    @Test
    void approvesAiAnswerAndLeavesOtherSelectedQuestionPending() throws Exception {
        long ai = question(review, "CASE_BASED");
        long manual = question(review, "MANUAL");
        long omitted = question(review, "MISUNDERSTANDING");
        select(ai, manual)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("ANSWER_APPROVE"))
                .andExpect(jsonPath("$.data.selectedCount").value(2))
                .andExpect(jsonPath("$.data.pendingQuestionIds[0]").value(ai))
                .andExpect(jsonPath("$.data.pendingQuestionIds[1]").value(manual));
        approve(owner, ai, "A")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"))
                .andExpect(jsonPath("$.data.correctOptionKey").value("A"))
                .andExpect(jsonPath("$.data.approvedAt").isString())
                .andExpect(jsonPath("$.data.pendingQuestionIds[0]").value(manual));
        assertThat(answers(ai)).containsExactly("A");
        assertThat(state(ai).get("approved_at")).isInstanceOf(Timestamp.class);
        assertThat(state(manual)).containsEntry("status", "SELECTED").containsEntry("approved_at", null);
        assertThat(state(omitted)).containsEntry("status", "DRAFT");
        approve(owner, omitted, "A").andExpect(status().isConflict());
        assertThat(step()).isEqualTo("ANSWER_APPROVE");
    }

    @Test
    void changesAnswerAndPreservesStoredEvidenceAndOtherOptions() throws Exception {
        long id = question(review, "MANUAL");
        jdbc.update(
                "update questions set reference_answer = 'NO', reference_answer_reason = 'legacy' where id = ?", id);
        jdbc.update("insert into question_evidences(question_id, source_page, evidence_text) values (?, 4, 'PDF')", id);
        var evidence = jdbc.queryForList("select * from question_evidences where question_id = ?", id);
        var texts = jdbc.queryForList(
                "select option_text from question_options where question_id = ? order by option_key", String.class, id);
        select(id).andExpect(status().isOk());
        approve(owner, id, "B")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pendingQuestionIds").isEmpty());
        assertThat(answers(id)).containsExactly("B");
        assertThat(jdbc.queryForList(
                        "select option_key from question_options where question_id = ? and is_critical order by option_key",
                        String.class,
                        id))
                .containsExactly("C");
        assertThat(jdbc.queryForList(
                        "select option_text from question_options where question_id = ? order by option_key",
                        String.class,
                        id))
                .isEqualTo(texts);
        assertThat(jdbc.queryForList("select * from question_evidences where question_id = ?", id))
                .isEqualTo(evidence);
        Map<String, Object> saved = state(id);
        assertThat(saved).containsEntry("reference_answer", "NO").containsEntry("reference_answer_reason", "legacy");
        approve(owner, id, "C")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.correctOptionKey").value("C"));
        assertThat(state(id)).containsEntry("status", "APPROVED");
        assertThat(answers(id)).containsExactly("C");
        assertThat(jdbc.queryForList("select * from question_evidences where question_id = ?", id))
                .isEqualTo(evidence);
        assertThat(jdbc.queryForList(
                        "select option_text from question_options where question_id = ? order by option_key",
                        String.class,
                        id))
                .isEqualTo(texts);
    }

    @Test
    void reapprovesInPersonaSelectionBeforeFirstExperiment() throws Exception {
        long id = question(review, "MANUAL");
        select(id).andExpect(status().isOk());
        approve(owner, id, "B").andExpect(status().isOk());
        complete(owner).andExpect(status().isOk());
        approve(other, id, "C").andExpect(status().isNotFound());
        approve(owner, id, "D").andExpect(status().isBadRequest());
        assertThat(answers(id)).containsExactly("B");
        approve(owner, id, "C")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));
        assertThat(answers(id)).containsExactly("C");
        assertThat(step()).isEqualTo("PERSONA_SELECT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "COMPLETED"})
    void rejectsReapprovalAfterExperimentStarts(String experimentStatus) throws Exception {
        long id = question(review, "MANUAL");
        select(id).andExpect(status().isOk());
        approve(owner, id, "B").andExpect(status().isOk());
        complete(owner).andExpect(status().isOk());
        var saved = state(id);
        jdbc.update("insert into experiments(review_id, status) values (?, ?)", review, experimentStatus);
        approve(owner, id, "C")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code")
                        .value(experimentStatus.equals("RUNNING") ? "REVIEW_PROCESSING" : "REVIEW_LOCKED"));
        assertThat(state(id)).isEqualTo(saved);
        assertThat(answers(id)).containsExactly("B");
    }

    @Test
    void validatesSelectionBeforeChangingAnyRows() throws Exception {
        long id = question(review, "CASE_BASED");
        long missingOption = question(review, "MANUAL");
        long sameOwnerWrongReview = question(review(owner), "MANUAL");
        long wrongOwner = question(review(other), "MANUAL");
        jdbc.update("delete from question_options where question_id = ? and option_key = 'C'", missingOption);
        select().andExpect(status().isBadRequest());
        select(id, id).andExpect(status().isBadRequest());
        mvc.perform(json(owner, put(SELECTION, review), "{\"questionIds\":[null]}"))
                .andExpect(status().isBadRequest());
        select(id, sameOwnerWrongReview).andExpect(status().isBadRequest());
        select(id, wrongOwner).andExpect(status().isNotFound());
        select(id, Long.MAX_VALUE).andExpect(status().isNotFound());
        select(id, missingOption)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_QUESTION_STATUS"));
        assertThat(step()).isEqualTo("QUESTION_SELECT");
        assertThat(state(id)).containsEntry("status", "DRAFT").containsEntry("approved_at", null);
        assertThat(answers(id)).containsExactly("A");
    }

    @Test
    void preservesExistingApprovalInTheSelectionAndClearsDeselectedStatus() throws Exception {
        long keep = question(review, "CASE_BASED");
        long omit = question(review, "MANUAL");
        long fresh = question(review, "MANUAL");
        jdbc.update("update questions set status = 'APPROVED', approved_at = now() where id in (?, ?)", keep, omit);
        Map<String, Object> saved = state(keep);
        select(keep, fresh)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pendingQuestionIds[0]").value(fresh))
                .andExpect(jsonPath("$.data.pendingQuestionIds.length()").value(1));
        assertThat(state(keep)).isEqualTo(saved);
        assertThat(state(omit)).containsEntry("status", "DRAFT").containsEntry("approved_at", null);
        assertThat(answers(omit)).containsExactly("A");
    }

    @Test
    void rejectsForeignOwnerWrongStageAndInvalidKeyAndKeepsStoredAnswer() throws Exception {
        long id = question(review, "MANUAL");
        approve(owner, id, "B")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_STATUS"));
        mvc.perform(json(other, put(SELECTION, review), "{\"questionIds\":[" + id + "]}"))
                .andExpect(status().isNotFound());
        select(id).andExpect(status().isOk());
        approve(other, id, "B").andExpect(status().isNotFound());
        approve(owner, id, "D").andExpect(status().isBadRequest());
        mvc.perform(json(owner, post(APPROVAL, id), "{}")).andExpect(status().isBadRequest());
        assertThat(state(id)).containsEntry("status", "SELECTED").containsEntry("approved_at", null);
        assertThat(answers(id)).containsExactly("A");
        jdbc.update("delete from question_options where question_id = ? and option_key = 'C'", id);
        approve(owner, id, "C").andExpect(status().isConflict());
        assertThat(state(id)).containsEntry("status", "SELECTED").containsEntry("approved_at", null);
        assertThat(answers(id)).containsExactly("A");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "COMPLETED"})
    void blocksSelectionAndApprovalAfterExperimentStarts(String experimentStatus) throws Exception {
        long id = question(review, "CASE_BASED");
        jdbc.update("insert into experiments(review_id, status) values (?, ?)", review, experimentStatus);
        String code = experimentStatus.equals("RUNNING") ? "REVIEW_PROCESSING" : "REVIEW_LOCKED";
        select(id).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code));
        jdbc.update("update reviews set current_step = 'ANSWER_APPROVE' where id = ?", review);
        jdbc.update("update questions set status = 'SELECTED' where id = ?", id);
        approve(owner, id, "B")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(code));
        assertThat(state(id)).containsEntry("status", "SELECTED").containsEntry("approved_at", null);
        assertThat(answers(id)).containsExactly("A");
    }

    @Test
    void rollsBackFlushedAnswerAndApprovalTogether() throws Exception {
        long id = question(review, "MANUAL");
        select(id).andExpect(status().isOk());
        assertThatThrownBy(() -> transaction.executeWithoutResult(ignored -> {
                    approval.approve(owner, id, "B");
                    questions.flush();
                    assertThat(answers(id)).containsExactly("B");
                    assertThat(state(id)).containsEntry("status", "APPROVED");
                    assertThat(state(id).get("approved_at")).isInstanceOf(Timestamp.class);
                    throw new IllegalStateException("force transaction rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(state(id)).containsEntry("status", "SELECTED").containsEntry("approved_at", null);
        assertThat(answers(id)).containsExactly("A");
    }

    @Test
    void concurrentApprovalWaitsForSelectionCommitAndUsesCommittedState() throws Exception {
        long id = question(review, "MANUAL");
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<QuestionApprovalService.ApprovalResult> pending = transaction.execute(ignored -> {
                selection.select(owner, review, List.of(id));
                Integer lockOwner = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                var future = executor.submit(() -> approval.approve(owner, id, "B"));
                assertThat(awaitBlockedBy(lockOwner)).isTrue();
                assertThat(future.isDone()).isFalse();
                return future;
            });
            assertThat(pending.get(5, TimeUnit.SECONDS).status()).isEqualTo(QuestionStatus.APPROVED);
        }
        assertThat(answers(id)).containsExactly("B");
    }

    @Test
    void completesOnlyWhenAllSelectedQuestionsHaveBeenApproved() throws Exception {
        long first = question(review, "CASE_BASED");
        long last = question(review, "MANUAL");
        long draft = question(review, "MANUAL");
        select(first, last).andExpect(status().isOk());
        approve(owner, first, "A").andExpect(status().isOk());
        complete(owner)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUESTION_NOT_APPROVED"))
                .andExpect(jsonPath("$.details.questionIds[0]").value(last));
        assertThat(step()).isEqualTo("ANSWER_APPROVE");

        approve(owner, last, "B")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pendingQuestionIds").isEmpty());
        assertThat(step()).isEqualTo("ANSWER_APPROVE");
        complete(owner)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewId").value(review))
                .andExpect(jsonPath("$.data.currentStep").value("PERSONA_SELECT"))
                .andExpect(jsonPath("$.data.approvedCount").value(2));
        assertThat(step()).isEqualTo("PERSONA_SELECT");
        assertThat(state(draft)).containsEntry("status", "DRAFT");
        complete(owner)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_STATUS"));
    }

    @Test
    void goesBackToSelectionKeepingApprovedAnswers() throws Exception {
        long approved = question(review, "CASE_BASED");
        long pending = question(review, "MANUAL");
        select(approved, pending).andExpect(status().isOk());
        approve(owner, approved, "B").andExpect(status().isOk());

        // 다른 회원은 찾을 수 없다
        back(other).andExpect(status().isNotFound());
        back(owner)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewId").value(review))
                .andExpect(jsonPath("$.data.currentStep").value("QUESTION_SELECT"));
        assertThat(step()).isEqualTo("QUESTION_SELECT");
        // 승인한 정답은 남는다
        assertThat(state(approved)).containsEntry("status", "APPROVED");
        assertThat(answers(approved)).containsExactly("B");
        // 이미 선택 단계면 다시 돌아갈 수 없다
        back(owner)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_STATUS"));

        // 다시 고르면 승인한 문항은 승인 상태 그대로, 승인 단계로 간다
        select(approved, pending)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pendingQuestionIds[0]").value(pending));
        assertThat(state(approved)).containsEntry("status", "APPROVED");
    }

    @Test
    void returnsFromPersonaSelectionAndReselectsWithoutLosingApproval() throws Exception {
        long approved = question(review, "CASE_BASED");
        long fresh = question(review, "MANUAL");
        select(approved).andExpect(status().isOk());
        approve(owner, approved, "B").andExpect(status().isOk());
        complete(owner).andExpect(status().isOk());
        var saved = state(approved);

        back(other).andExpect(status().isNotFound());
        back(owner)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("QUESTION_SELECT"));
        select(approved, fresh).andExpect(status().isOk());
        assertThat(state(approved)).isEqualTo(saved);
        assertThat(answers(approved)).containsExactly("B");
        assertThat(state(fresh)).containsEntry("status", "SELECTED");
        assertThat(step()).isEqualTo("ANSWER_APPROVE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "COMPLETED"})
    void cannotReturnFromPersonaSelectionAfterExperimentStarts(String experimentStatus) throws Exception {
        jdbc.update("update reviews set current_step = 'PERSONA_SELECT' where id = ?", review);
        jdbc.update("insert into experiments(review_id, status) values (?, ?)", review, experimentStatus);
        back(owner)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code")
                        .value(experimentStatus.equals("RUNNING") ? "REVIEW_PROCESSING" : "REVIEW_LOCKED"));
        assertThat(step()).isEqualTo("PERSONA_SELECT");
    }

    @Test
    void rejectsCompletionWithNoApprovalOrMissingAccess() throws Exception {
        complete(owner)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_STATUS"));
        jdbc.update("update reviews set current_step = 'ANSWER_APPROVE' where id = ?", review);
        complete(other).andExpect(status().isNotFound());
        mvc.perform(post(COMPLETION, review).cookie(accessCookie(owner)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_CSRF_TOKEN"));
        complete(owner)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUESTION_NOT_APPROVED"))
                .andExpect(jsonPath("$.details.questionIds").isEmpty());
        assertThat(step()).isEqualTo("ANSWER_APPROVE");
    }

    @Test
    void completionWaitsForLastApprovalToCommit() throws Exception {
        long id = question(review, "MANUAL");
        select(id).andExpect(status().isOk());
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<QuestionApprovalService.CompletionResult> pending = transaction.execute(ignored -> {
                approval.approve(owner, id, "B");
                Integer lockOwner = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                var future = executor.submit(() -> approval.complete(owner, review));
                assertThat(awaitBlockedBy(lockOwner)).isTrue();
                assertThat(future.isDone()).isFalse();
                return future;
            });
            assertThat(pending.get(5, TimeUnit.SECONDS).approvedCount()).isEqualTo(1);
        }
        assertThat(step()).isEqualTo("PERSONA_SELECT");
    }

    @Test
    void documentsQuestionEndpointsInSwagger() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['" + SELECTION + "'].put").exists())
                .andExpect(jsonPath("$.paths['" + APPROVAL + "'].post").exists())
                .andExpect(jsonPath("$.paths['" + COMPLETION + "'].post").exists())
                .andExpect(jsonPath("$.components.schemas.SelectionRequest.properties.questionIds")
                        .exists())
                .andExpect(jsonPath("$.components.schemas.ApprovalRequest.properties.correctOptionKey")
                        .exists());
    }

    private boolean awaitBlockedBy(int backendPid) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        do {
            jdbc.execute("select pg_stat_clear_snapshot()");
            if (Boolean.TRUE.equals(jdbc.queryForObject(
                    "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
                    Boolean.class,
                    backendPid))) {
                return true;
            }
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        } while (System.nanoTime() < deadline);
        return false;
    }

    private ResultActions select(long... ids) throws Exception {
        return mvc.perform(json(owner, put(SELECTION, review), "{\"questionIds\":" + Arrays.toString(ids) + "}"));
    }

    private ResultActions approve(long member, long id, String key) throws Exception {
        return mvc.perform(json(member, post(APPROVAL, id), "{\"correctOptionKey\":\"" + key + "\"}"));
    }

    private ResultActions back(long member) throws Exception {
        return mvc.perform(withCsrf(
                post("/api/v1/reviews/{reviewId}/questions/back", review).cookie(accessCookie(member))));
    }

    private ResultActions complete(long member) throws Exception {
        return mvc.perform(withCsrf(post(COMPLETION, review).cookie(accessCookie(member))));
    }

    private MockHttpServletRequestBuilder json(long member, MockHttpServletRequestBuilder builder, String body) {
        return withCsrf(builder.cookie(accessCookie(member))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private long member() {
        return jdbc.queryForObject(
                "insert into members(employee_number, name, password_hash) values (?, 'test', 'unused') returning id",
                Long.class,
                UUID.randomUUID().toString().substring(0, 16));
    }

    private long review(long member) {
        return jdbc.queryForObject(
                "insert into reviews(member_id, current_step) values (?, 'QUESTION_SELECT') returning id",
                Long.class,
                member);
    }

    private long question(long reviewId, String source) {
        long id = jdbc.queryForObject(
                "insert into questions(review_id, source_type, question_text) values (?, ?, '금액은 얼마인가?') returning id",
                Long.class,
                reviewId,
                source);
        jdbc.update("""
                insert into question_options(question_id, option_key, option_text, is_correct, is_critical)
                values (?, 'A', '100', true, false), (?, 'B', '200', false, true), (?, 'C', '300', false, true)
                """, id, id, id);
        return id;
    }

    private List<String> answers(long id) {
        return jdbc.queryForList(
                "select option_key from question_options where question_id = ? and is_correct", String.class, id);
    }

    private Map<String, Object> state(long id) {
        return jdbc.queryForMap(
                "select status, approved_at, reference_answer, reference_answer_reason from questions where id = ?",
                id);
    }

    private String step() {
        return jdbc.queryForObject("select current_step from reviews where id = ?", String.class, review);
    }
}
