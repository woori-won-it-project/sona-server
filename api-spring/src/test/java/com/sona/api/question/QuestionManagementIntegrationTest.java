package com.sona.api.question;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.sona.api.global.auth.AuthSessionService;
import com.sona.api.global.auth.CsrfTokenService;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.application.ManualQuestionJobService;
import com.sona.api.question.application.ManualQuestionValidator;
import jakarta.persistence.EntityManager;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(properties = "sona.question.manual-queue=off")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class QuestionManagementIntegrationTest {
    private static final String LIST = "/api/v1/reviews/{reviewId}/questions";
    private static final String ITEM = "/api/v1/questions/{questionId}";
    private static final String ORIGINAL = "암 입원비는 1회 입원당 최대 며칠까지 지급되나요?";
    private static final String CHANGED = "암 치료비는 최초 진단일부터 최대 몇 회까지 지급되나요?";
    private static final String TYPED = "청약을 철회할 때 보험료 반환 기한은 접수일부터  며칠(영업일)입니까?";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    EntityManager entityManager;

    @Autowired
    CsrfTokenService csrf;

    @Autowired
    ManualQuestionJobService manualJobs;

    @MockitoBean
    AuthSessionService sessions;

    @MockitoBean
    ManualQuestionValidator validator;

    private Long owner;
    private Long other;
    private Long review;
    private Long terms;

    @BeforeEach
    void prepare() {
        owner = member("question-owner");
        other = member("question-other");
        review = jdbc.queryForObject("""
                insert into reviews(member_id, current_step, updated_at)
                values (?, 'QUESTION_SELECT', TIMESTAMP '2000-01-01 00:00:00') returning id
                """, Long.class, owner);
        terms = terms(1L);
        when(sessions.requireMember(any())).thenAnswer(invocation -> {
            HttpServletRequest request = invocation.getArgument(0);
            Cookie[] cookies = request.getCookies();
            if (cookies == null) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED);
            }
            return Arrays.stream(cookies)
                    .filter(c -> "accessToken".equals(c.getName()))
                    .findFirst()
                    .map(Cookie::getValue)
                    .map(Long::valueOf)
                    .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED));
        });
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from reviews where id = ?", review);
        jdbc.update("delete from members where id in (?, ?)", owner, other);
    }

    @Test
    void listsOnlyOwnedQuestionsInIdOrderAndIncludesEmptyList() throws Exception {
        mvc.perform(auth(get(LIST, review), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        Long first = question("CASE_BASED", "DRAFT");
        Long second = question("MANUAL", "SELECTED");
        mvc.perform(auth(get(LIST, review), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].questionId").value(first))
                .andExpect(jsonPath("$.data[0].sourceType").value("CASE_BASED"))
                .andExpect(jsonPath("$.data[1].questionId").value(second))
                .andExpect(jsonPath("$.data[1].status").value("SELECTED"));
        mvc.perform(auth(get(LIST, review), other)).andExpect(status().isNotFound());
        mvc.perform(get(LIST, review)).andExpect(status().isUnauthorized());
    }

    @Test
    @Transactional
    void readsClauseAndCaseMetadataAndPreservesTextAfterCaseRemoval() throws Exception {
        Long question = question("CASE_BASED", "DRAFT");
        terms(2L);
        Long clause = jdbc.queryForObject("""
                insert into clauses(document_id, clause_number, title, content, start_page, end_page, sequence)
                values (?, '제7조', '보장', '약관', 3, 4, 1) returning id
                """, Long.class, terms);
        Long source = jdbc.queryForObject("""
                insert into dispute_case(doc_kind, source_key, source_url, title, registered_at)
                values ('DECISION', '64440', 'https://example.invalid/question-fixture', '검증용 사례', date '2006-09-01')
                returning id
                """, Long.class);
        Long chunk = jdbc.queryForObject("""
                insert into case_chunk(dispute_case_id, chunk_type, content, content_hash, char_count)
                values (?, 'CASE_BODY', '원문', repeat('0', 64), 2) returning id
                """, Long.class, source);
        jdbc.update(
                "insert into question_evidences(question_id, clause_id, source_page, evidence_text) values (?, ?, 4, '약관')",
                question,
                clause);
        jdbc.update(
                "insert into question_evidences(question_id, case_chunk_id, evidence_text) values (?, ?, '사례 원문 사본')",
                question,
                chunk);

        mvc.perform(auth(get(ITEM, question), other)).andExpect(status().isNotFound());
        mvc.perform(auth(get(ITEM, question), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evidences[0].filename").value("terms.pdf"))
                .andExpect(jsonPath("$.data.evidences[0].documentId").value(terms))
                .andExpect(jsonPath("$.data.evidences[0].clauseNumber").value("제7조"))
                .andExpect(jsonPath("$.data.evidences[0].sourcePage").value(4))
                .andExpect(jsonPath("$.data.evidences[1].disputeCaseId").value(source))
                .andExpect(jsonPath("$.data.evidences[1].caseTitle").value("검증용 사례"))
                .andExpect(jsonPath("$.data.evidences[1].sourceUrl").value("https://example.invalid/question-fixture"))
                .andExpect(jsonPath("$.data.evidences[1].docKind").value("DECISION"))
                .andExpect(jsonPath("$.data.evidences[1].sourceKey").value("64440"))
                .andExpect(jsonPath("$.data.evidences[1].registeredAt").value("2006-09-01"))
                // 약관 근거에는 분쟁 출처가 없다
                .andExpect(jsonPath("$.data.evidences[0].docKind").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[0].registeredAt").value(nullValue()));

        jdbc.update("delete from case_chunk where id = ?", chunk);
        entityManager.clear();
        mvc.perform(auth(get(ITEM, question), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evidences[1].caseChunkId").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[1].evidenceText").value("사례 원문 사본"))
                // 원문이 지워지면 출처 필드도 모두 null (예외 없음)
                .andExpect(jsonPath("$.data.evidences[1].disputeCaseId").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[1].caseTitle").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[1].sourceUrl").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[1].docKind").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[1].sourceKey").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[1].registeredAt").value(nullValue()));
    }

    @Test
    void resolvesUnlinkedEvidenceFilenamesOnlyForUniqueDocumentsOfTheOwnedReview() throws Exception {
        Long question = question("MISUNDERSTANDING", "DRAFT");
        jdbc.update("""
                insert into documents(review_id, document_type, version, original_filename, s3_path)
                values (?, 'PRODUCT_GUIDE', 1, '상품설명서.pdf', 'fixture-guide-v1')
                """, review);
        jdbc.update("""
                insert into question_evidences(question_id, source_page, evidence_text)
                values (?, 50, '[약관 근거] 제33조'),
                       (?, 8, '[상품설명서 근거]' || chr(10) || '상품설명서 인용문'),
                       (?, 9, '문서 유형을 알 수 없는 인용문')
                """, question, question, question);

        mvc.perform(auth(get(ITEM, question), other)).andExpect(status().isNotFound());
        mvc.perform(auth(get(ITEM, question), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evidences[0].filename").value("terms.pdf"))
                .andExpect(jsonPath("$.data.evidences[0].clauseId").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[0].documentId").value(nullValue()))
                .andExpect(jsonPath("$.data.evidences[0].sourcePage").value(50))
                .andExpect(jsonPath("$.data.evidences[1].filename").value("상품설명서.pdf"))
                .andExpect(jsonPath("$.data.evidences[1].sourcePage").value(8))
                .andExpect(jsonPath("$.data.evidences[2].filename").value(nullValue()));

        jdbc.update("""
                insert into documents(review_id, document_type, version, original_filename, s3_path)
                values (?, 'PRODUCT_GUIDE', 2, '상품설명서-v2.pdf', 'fixture-guide-v2')
                """, review);

        mvc.perform(auth(get(ITEM, question), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evidences[0].filename").value("terms.pdf"))
                .andExpect(jsonPath("$.data.evidences[1].filename").value(nullValue()));
    }

    @Test
    void acceptsAsyncCreateDeduplicatesDeliveryAndRestrictsJobVisibility() throws Exception {
        var submit = write(post(LIST, review), owner)
                .header("Prefer", "respond-async")
                .content(body(ORIGINAL));
        String location = mvc.perform(submit)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andReturn()
                .getResponse()
                .getHeader("Location");
        UUID jobId = UUID.fromString(location.substring(location.lastIndexOf('/') + 1));
        mvc.perform(submit)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.jobId").value(jobId.toString()));
        mvc.perform(auth(get(location), other)).andExpect(status().isNotFound());
        verifyNoInteractions(validator);

        manualJobs.run(jobId);
        manualJobs.run(jobId);
        Number questionId = JsonPath.read(
                mvc.perform(auth(get(location), owner))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString(),
                "$.data.questionId");
        assertThat(jdbc.queryForObject("select count(*) from questions where review_id = ?", Long.class, review))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                        "select count(*) from question_options where question_id = ?",
                        Long.class,
                        questionId.longValue()))
                .isEqualTo(3L);
        assertThat(evidenceCount(questionId.longValue())).isEqualTo(1);
    }

    @Test
    void asyncEditFailureKeepsPreviousQuestionAndSuccessfulRetryReplacesIt() throws Exception {
        Long questionId = question("MANUAL", "DRAFT");
        jdbc.update("update questions set question_text = ? where id = ?", ORIGINAL, questionId);
        doThrow(new BusinessException(ErrorCode.QUESTION_VALIDATION_FAILED, Map.of("reason", "YES_NO_ANSWER")))
                .when(validator)
                .validate(eq(CHANGED), any());
        var request = write(patch(ITEM, questionId), owner)
                .header("Prefer", "respond-async")
                .content(body(CHANGED));
        String failed = mvc.perform(request)
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getHeader("Location");
        manualJobs.run(UUID.fromString(failed.substring(failed.lastIndexOf('/') + 1)));
        mvc.perform(auth(get(failed), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.failure.code").value("QUESTION_VALIDATION_FAILED"));
        mvc.perform(auth(get(ITEM, questionId), owner))
                .andExpect(jsonPath("$.data.questionText").value(ORIGINAL));

        org.mockito.Mockito.reset(validator);
        String retried = mvc.perform(request)
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getHeader("Location");
        manualJobs.run(UUID.fromString(retried.substring(retried.lastIndexOf('/') + 1)));
        mvc.perform(auth(get(retried), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.questionId").value(questionId));
        mvc.perform(auth(get(ITEM, questionId), owner))
                .andExpect(jsonPath("$.data.questionText").value(CHANGED));
    }

    @Test
    void createsDraftManualQuestionAndReadsItByReturnedId() throws Exception {
        mvc.perform(auth(get(LIST, review), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(auth(post(LIST, review), owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(ORIGINAL)))
                .andExpect(status().isForbidden());
        var created = mvc.perform(write(post(LIST, review), owner).content(body("  " + ORIGINAL + "  ")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.questionId").isNumber())
                .andExpect(jsonPath("$.data", aMapWithSize(1)))
                .andReturn();
        Number questionId = JsonPath.read(created.getResponse().getContentAsString(), "$.data.questionId");
        mvc.perform(auth(get(ITEM, questionId), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.questionId").value(questionId))
                .andExpect(jsonPath("$.data.questionText").value(ORIGINAL));
        var row = jdbc.queryForMap("select * from questions where review_id = ?", review);
        assertThat(row.get("source_type")).isEqualTo("MANUAL");
        assertThat(row.get("status")).isEqualTo("DRAFT");
        assertThat(row.get("question_text")).isEqualTo(ORIGINAL);
        assertThat(row.get("reference_answer")).isNull();
        assertThat(row.get("reference_answer_reason")).isNull();
        assertThat(row.get("generation_reason")).isNull();
        assertThat(evidenceCount((Long) row.get("id"))).isEqualTo(1);
        assertThat(jdbc.queryForObject("select updated_at from reviews where id = ?", LocalDateTime.class, review))
                .isAfter(LocalDateTime.of(2000, 1, 1, 0, 0));
    }

    @Test
    void generatesNumericOnlyThreeChoiceOptionsAndPersistsThemForManualQuestion() throws Exception {
        mvc.perform(write(post(LIST, review), owner).content(body("유방암은 계약일로부터 며칠 경과 이전 발생 시 별도 지급률이 적용되나요?")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.questionId").isNumber());
        Long question = jdbc.queryForObject("select id from questions where review_id = ?", Long.class, review);
        var rows = jdbc.queryForList(
                "select option_text, is_correct, is_critical from question_options where question_id = ?", question);
        assertThat(rows).hasSize(3);
        assertThat(rows).extracting(row -> row.get("option_text")).containsExactlyInAnyOrder("90", "180", "730");
        assertThat(rows)
                .filteredOn(row -> Boolean.TRUE.equals(row.get("is_correct")))
                .hasSize(1);
        assertThat(rows)
                .filteredOn(row -> Boolean.TRUE.equals(row.get("is_critical")))
                .hasSize(1);
        assertThat(evidenceCount(question)).isEqualTo(1);

        mvc.perform(auth(get(ITEM, question), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.options.length()").value(3))
                .andExpect(jsonPath("$.data.options[0].optionText").isNotEmpty());
    }

    @Test
    void blocksNormalizedDuplicates() throws Exception {
        question("MANUAL", "DRAFT");
        String duplicate = "암 입원비는 1회 입원당 최대 며칠까지 지급 되나요?";
        mvc.perform(write(post(LIST, review), owner).content(body(duplicate)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("QUESTION_VALIDATION_FAILED"))
                .andExpect(jsonPath("$.details.reason").value("DUPLICATE_QUESTION"));
        assertThat(questionCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"암 입원비는 1회 입원당 최대 며칠까지 보장되나요?, HIGH_SIMILARITY", "이것에 대한 보험금은 얼마인가요?, UNCLEAR_REFERENCE"})
    void blocksWarningsOnCreateAndUpdateEvenWithLegacyConfirmation(String text, String warning) throws Exception {
        question("MANUAL", "DRAFT");
        mvc.perform(write(post(LIST, review), owner).content(body(CHANGED))).andExpect(status().isCreated());
        Long target = jdbc.queryForObject(
                "select id from questions where review_id = ? and question_text = ?", Long.class, review, CHANGED);

        for (var create : List.of(post(LIST, review), post(LIST, review).queryParam("confirmWarnings", "true"))) {
            expectWarning(create, text, warning)
                    .andExpect(jsonPath("$.details.questionId").doesNotExist());
        }
        for (var update : List.of(patch(ITEM, target), patch(ITEM, target).queryParam("confirmWarnings", "true"))) {
            expectWarning(update, text, warning)
                    .andExpect(jsonPath("$.details.questionId").value(target));
        }
        assertThat(questionCount()).isEqualTo(2);
        assertThat(jdbc.queryForObject("select question_text from questions where id = ?", String.class, target))
                .isEqualTo(CHANGED);
    }

    private ResultActions expectWarning(MockHttpServletRequestBuilder request, String text, String warning)
            throws Exception {
        return mvc.perform(write(request, owner).content(body(text)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUESTION_VALIDATION_WARNING"))
                .andExpect(jsonPath("$.details.status").value("WARNING"))
                .andExpect(jsonPath("$.details.warnings[0].code").value(warning))
                .andExpect(jsonPath("$.details.warnings[0].similarity").isNumber())
                .andExpect(jsonPath("$.details.warnings[0].message").isNotEmpty())
                .andExpect(jsonPath("$.details.suggestedQuestionText").doesNotExist());
    }

    @Test
    void excludesTheQuestionBeingEditedFromSimilarityWarnings() throws Exception {
        Long existing = question("MANUAL", "DRAFT");
        String revised = "암 입원비는 1회 입원당 최대 며칠까지 보장되나요?";
        mvc.perform(write(patch(ITEM, existing), owner).content(body(revised)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.questionText").value(revised));
        assertThat(questionCount()).isEqualTo(1);
    }

    @Test
    void returnsNumericQuestionGuidanceForAStatementAndLeavesTheReviewUntouched() throws Exception {
        String text = "해약시 만기환급금을 받을 수 있다.";
        doThrow(new BusinessException(
                        ErrorCode.QUESTION_VALIDATION_FAILED,
                        Map.of("field", "questionText", "reason", "NOT_NUMERIC_ANSWERABLE")))
                .when(validator)
                .validate(text, "fixture-only-v1");
        mvc.perform(write(post(LIST, review), owner).content(body(text)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("QUESTION_VALIDATION_FAILED"))
                .andExpect(jsonPath("$.details.reason").value("NOT_NUMERIC_ANSWERABLE"))
                .andExpect(jsonPath("$.message").value("약관을 근거로 하나의 숫자로 답할 수 있도록 단위와 기준이 명확한 질문을 입력해 주세요."));
        assertThat(questionCount()).isZero();
    }

    @Test
    void replacesExistingOptionsWhenTheNumericQuestionIsEdited() throws Exception {
        mvc.perform(write(post(LIST, review), owner).content(body(ORIGINAL))).andExpect(status().isCreated());
        Long question = jdbc.queryForObject("select id from questions where review_id = ?", Long.class, review);
        var before = jdbc.queryForList("select id from question_options where question_id = ?", Long.class, question);
        mvc.perform(write(patch(ITEM, question), owner).content(body(CHANGED)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.options.length()").value(3));
        var after = jdbc.queryForList("select id from question_options where question_id = ?", Long.class, question);
        assertThat(after).hasSize(3).doesNotContainAnyElementsOf(before);
        assertThat(evidenceCount(question)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"questionText\":null}", "{\"questionText\":42}", "{\"questionText\":\"   \"}"})
    void rejectsInvalidBasicInput(String json) throws Exception {
        mvc.perform(write(post(LIST, review), owner).content(json))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        verifyNoInteractions(validator);
    }

    @Test
    void keepsAnswerForEquivalentTextAndClearsItOnlyOnChange() throws Exception {
        Long question = question("MANUAL", "SELECTED");
        jdbc.update(
                "update questions set reference_answer='YES', reference_answer_reason='근거 설명' where id=?", question);
        jdbc.update("insert into question_evidences(question_id, evidence_text) values (?, '답안 근거')", question);
        mvc.perform(write(patch(ITEM, question), owner).content(body(" " + ORIGINAL + " ")))
                .andExpect(status().isOk());
        verifyNoInteractions(validator);
        assertThat(jdbc.queryForObject("select reference_answer from questions where id=?", String.class, question))
                .isEqualTo("YES");
        assertThat(evidenceCount(question)).isEqualTo(1);

        mvc.perform(write(patch(ITEM, question), owner).content(body(CHANGED)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.questionId").value(question))
                .andExpect(jsonPath("$.data.status").value("SELECTED"));
        assertThat(jdbc.queryForMap(
                        "select reference_answer, reference_answer_reason from questions where id=?", question))
                .containsEntry("reference_answer", null)
                .containsEntry("reference_answer_reason", null);
        assertThat(evidenceCount(question)).isEqualTo(1);
    }

    @Test
    void rejectsProtectedQuestionsAndHardDeletesOwnedManualDraft() throws Exception {
        Long approved = question("MANUAL", "APPROVED");
        Long recommended = question("MISUNDERSTANDING", "DRAFT");
        Long manual = question("MANUAL", "DRAFT");
        mvc.perform(write(patch(ITEM, approved), owner).content(body(TYPED)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_QUESTION_STATUS"));
        mvc.perform(write(delete(ITEM, approved), owner))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_QUESTION_STATUS"));
        mvc.perform(write(patch(ITEM, recommended), owner).content(body(TYPED)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("허용되지 않는 질문 출처 또는 상태입니다."));
        mvc.perform(write(delete(ITEM, manual), other)).andExpect(status().isNotFound());
        jdbc.update("insert into question_evidences(question_id, evidence_text) values (?, '답안 근거')", manual);
        mvc.perform(write(delete(ITEM, manual), owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("질문이 삭제되었습니다."));
        assertThat(jdbc.queryForObject("select count(*) from questions where id=?", Long.class, manual))
                .isZero();
        assertThat(evidenceCount(manual)).isZero();
        verifyNoInteractions(validator);
    }

    @Test
    void followsExistingExperimentLockAndRejectsWrongStage() throws Exception {
        jdbc.update("update reviews set current_step='DOC_UPLOAD' where id=?", review);
        mvc.perform(write(post(LIST, review), owner).content(body(ORIGINAL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_STATUS"));
        jdbc.update("update reviews set current_step='QUESTION_SELECT' where id=?", review);
        jdbc.update("insert into experiments(review_id, status) values (?, 'FAILED')", review);
        mvc.perform(write(post(LIST, review), owner).content(body(ORIGINAL))).andExpect(status().isCreated());
        Long active = jdbc.queryForObject(
                "insert into experiments(review_id, status) values (?, 'RUNNING') returning id", Long.class, review);
        mvc.perform(write(post(LIST, review), owner).content(body(ORIGINAL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_PROCESSING"));
        jdbc.update("update experiments set status='COMPLETED' where id=?", active);
        mvc.perform(write(post(LIST, review), owner).content(body(ORIGINAL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
    }

    @Test
    void validatesLatestTermsKeyWithoutAClauseAndRejectsMissingTerms() throws Exception {
        long latest = terms(2L);
        doAnswer(invocation -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                            .isFalse();
                    assertThat(invocation.getArgument(1, String.class)).isEqualTo("fixture-only-v2");
                    return null;
                })
                .when(validator)
                .validate(any(), any());
        mvc.perform(write(post(LIST, review), owner).content(body(ORIGINAL))).andExpect(status().isCreated());
        jdbc.update("delete from documents where id in (?, ?)", terms, latest);
        mvc.perform(write(post(LIST, review), owner).content(body(CHANGED)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QUESTION_VALIDATION_CONTEXT_UNAVAILABLE"))
                .andExpect(jsonPath("$.details.reason").value("TERMS_DOCUMENT_MISSING"));
        assertThat(questionCount()).isEqualTo(1);
    }

    @Test
    void rejectsBeforeWritingAndPreservesAllPatchValuesOnFailure() throws Exception {
        Long question = question("MANUAL", "SELECTED");
        jdbc.update("update questions set reference_answer='NO', reference_answer_reason='답안 설명' where id=?", question);
        jdbc.update("insert into question_evidences(question_id, evidence_text) values (?, '답안 근거')", question);
        var original = jdbc.queryForMap("select * from questions where id = ?", question);
        var reviewUpdatedAt =
                jdbc.queryForObject("select updated_at from reviews where id = ?", LocalDateTime.class, review);

        String unrelated = "1+1은?";
        doThrow(new BusinessException(
                        ErrorCode.QUESTION_VALIDATION_FAILED,
                        Map.of("field", "questionText", "reason", "PRODUCT_UNRELATED")))
                .when(validator)
                .validate(unrelated, "fixture-only-v1");
        mvc.perform(write(post(LIST, review), owner).content(body(unrelated)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("QUESTION_VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value("등록한 보험상품의 약관과 관련된 질문만 입력해 주세요."))
                .andExpect(jsonPath("$.details.reason").value("PRODUCT_UNRELATED"))
                .andExpect(jsonPath("$.details.questionId").doesNotExist());
        mvc.perform(write(patch(ITEM, question), owner).content(body(unrelated)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("등록한 보험상품의 약관과 관련된 질문만 입력해 주세요."))
                .andExpect(jsonPath("$.details.questionId").value(question));

        doThrow(new BusinessException(
                        ErrorCode.QUESTION_VALIDATION_CONTEXT_UNAVAILABLE, Map.of("reason", "REQUIRED_TERMS_MISSING")))
                .when(validator)
                .validate(CHANGED, "fixture-only-v1");
        mvc.perform(write(patch(ITEM, question), owner).content(body(CHANGED)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.details.questionId").value(question));

        doThrow(new BusinessException(ErrorCode.AI_CALL_FAILED)).when(validator).validate(CHANGED, "fixture-only-v1");
        mvc.perform(write(patch(ITEM, question), owner).content(body(CHANGED)))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("AI_CALL_FAILED"));
        assertThat(questionCount()).isEqualTo(1);
        assertThat(jdbc.queryForMap("select * from questions where id = ?", question))
                .isEqualTo(original);
        assertThat(evidenceCount(question)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select updated_at from reviews where id = ?", LocalDateTime.class, review))
                .isEqualTo(reviewUpdatedAt);
    }

    @Test
    void ignoresLegacyCorrectionParameterAndSavesSubmittedText() throws Exception {
        mvc.perform(write(post(LIST, review), other).content(body(TYPED))).andExpect(status().isNotFound());
        mvc.perform(auth(post(LIST, review), owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(TYPED)))
                .andExpect(status().isForbidden());
        verifyNoInteractions(validator);
        mvc.perform(write(post(LIST, review), owner)
                        .queryParam("suggestCorrection", "true")
                        .content(body(TYPED)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.questionId").isNumber())
                .andExpect(jsonPath("$.data", aMapWithSize(1)));
        assertThat(jdbc.queryForObject("select question_text from questions where review_id = ?", String.class, review))
                .isEqualTo(TYPED);
        verify(validator).validate(TYPED, "fixture-only-v1");
    }

    @Test
    void documentsManualQuestionWritesWithoutQueryParameters() throws Exception {
        String createParameters = "$.paths['" + LIST + "'].post.parameters";
        String updateParameters = "$.paths['" + ITEM + "'].patch.parameters";
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath(createParameters + "[?(@.in == 'path')].name").value(contains("reviewId")))
                .andExpect(
                        jsonPath(updateParameters + "[?(@.in == 'path')].name").value(contains("questionId")))
                .andExpect(jsonPath(createParameters + "[?(@.in == 'query')]").isEmpty())
                .andExpect(jsonPath(updateParameters + "[?(@.in == 'query')]").isEmpty());
    }

    @Test
    void keepsExistingAnswerUntilFinalTextIsValidatedAndSaved() throws Exception {
        Long question = question("MANUAL", "SELECTED");
        jdbc.update(
                "update questions set reference_answer='YES', reference_answer_reason='기존 설명' where id=?", question);
        jdbc.update("insert into question_evidences(question_id, evidence_text) values (?, '기존 근거')", question);
        var original = jdbc.queryForMap("select * from questions where id = ?", question);
        var reviewUpdatedAt =
                jdbc.queryForObject("select updated_at from reviews where id = ?", LocalDateTime.class, review);

        String changedMeaning = "90일 전에는 통원도 보장됩니까?";
        doThrow(new BusinessException(
                        ErrorCode.QUESTION_VALIDATION_FAILED,
                        Map.of("field", "questionText", "reason", "AMBIGUOUS_WORDING")))
                .when(validator)
                .validate(changedMeaning, "fixture-only-v1");
        mvc.perform(write(patch(ITEM, question), owner).content(body(changedMeaning)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.details.reason").value("AMBIGUOUS_WORDING"));
        assertThat(jdbc.queryForMap("select * from questions where id = ?", question))
                .isEqualTo(original);
        assertThat(evidenceCount(question)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select updated_at from reviews where id = ?", LocalDateTime.class, review))
                .isEqualTo(reviewUpdatedAt);

        mvc.perform(write(patch(ITEM, question), owner)
                        .queryParam("suggestCorrection", "true")
                        .content(body(TYPED)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.questionText").value(TYPED))
                .andExpect(jsonPath("$.data.status").value("SELECTED"));
        assertThat(jdbc.queryForMap(
                        "select question_text, reference_answer, reference_answer_reason from questions where id = ?",
                        question))
                .containsEntry("question_text", TYPED)
                .containsEntry("reference_answer", null)
                .containsEntry("reference_answer_reason", null);
        assertThat(evidenceCount(question)).isEqualTo(1);
    }

    @Test
    void rechecksQuestionStageAndTermsAfterValidation() throws Exception {
        Long question = question("MANUAL", "DRAFT");
        mvc.perform(write(patch(ITEM, question), other).content(body(CHANGED))).andExpect(status().isNotFound());
        verifyNoInteractions(validator);
        assertConflictAfter(
                question,
                () -> {
                    try {
                        mvc.perform(write(patch(ITEM, question), owner).content(body("먼저 저장된 문구")))
                                .andExpect(status().isOk());
                    } catch (Exception failure) {
                        throw new CompletionException(failure);
                    }
                },
                "QUESTION_VALIDATION_CONFLICT",
                "QUESTION_CHANGED");
        assertConflictAfter(question, () -> terms(2L), "QUESTION_VALIDATION_CONFLICT", "TERMS_CHANGED");
        assertConflictAfter(
                question,
                () -> jdbc.update("update reviews set current_step='ANSWER_APPROVE' where id=?", review),
                "INVALID_REVIEW_STATUS",
                null);
        assertThat(jdbc.queryForObject("select question_text from questions where id=?", String.class, question))
                .isEqualTo("먼저 저장된 문구");
    }

    private void assertConflictAfter(Long question, Runnable concurrentChange, String code, String reason)
            throws Exception {
        var validationStarted = new CountDownLatch(1);
        var finishValidation = new CountDownLatch(1);
        doAnswer(invocation -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                            .isFalse();
                    validationStarted.countDown();
                    assertThat(finishValidation.await(5, TimeUnit.SECONDS)).isTrue();
                    throw new BusinessException(
                            ErrorCode.QUESTION_VALIDATION_FAILED,
                            Map.of("field", "questionText", "reason", "AMBIGUOUS_WORDING"));
                })
                .when(validator)
                .validate(eq(CHANGED), any());
        var request = CompletableFuture.supplyAsync(() -> {
            try {
                return mvc.perform(write(patch(ITEM, question), owner).content(body(CHANGED)));
            } catch (Exception failure) {
                throw new CompletionException(failure);
            }
        });
        try {
            assertThat(validationStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject("select id from reviews where id = ? for update nowait", Long.class, review))
                    .isEqualTo(review);
            concurrentChange.run();
        } finally {
            finishValidation.countDown();
        }
        var response = request.get(5, TimeUnit.SECONDS)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(code));
        if (reason != null) {
            response.andExpect(jsonPath("$.details.reason").value(reason));
        }
    }

    private Long terms(long version) {
        return jdbc.queryForObject("""
                insert into documents(review_id, document_type, version, original_filename, s3_path)
                values (?, 'TERMS', ?, 'terms.pdf', ?) returning id
                """, Long.class, review, version, "fixture-only-v" + version);
    }

    private int questionCount() {
        return jdbc.queryForObject("select count(*) from questions where review_id = ?", Integer.class, review);
    }

    private Long member(String employee) {
        return jdbc.queryForObject(
                "insert into members(employee_number, name, password_hash) values (?, ?, 'unused') returning id",
                Long.class,
                employee,
                employee);
    }

    private Long question(String source, String status) {
        return jdbc.queryForObject(
                "insert into questions(review_id, source_type, question_text, status) values (?, ?, ?, ?) returning id",
                Long.class,
                review,
                source,
                ORIGINAL,
                status);
    }

    private Long evidenceCount(Long question) {
        return jdbc.queryForObject("select count(*) from question_evidences where question_id=?", Long.class, question);
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, Long member) {
        return request.cookie(new Cookie("accessToken", String.valueOf(member)));
    }

    private MockHttpServletRequestBuilder write(MockHttpServletRequestBuilder request, Long member) {
        String token = csrf.issue();
        return auth(request, member)
                .cookie(new Cookie("XSRF-TOKEN", token))
                .header("X-XSRF-TOKEN", token)
                .contentType(MediaType.APPLICATION_JSON);
    }

    private static String body(String text) {
        return "{\"questionText\":\"" + text + "\"}";
    }
}
