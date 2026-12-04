package com.sona.api.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentStorage.FailureReason;
import com.sona.api.document.application.DocumentStorage.Metadata;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.auth.AuthenticatedMockMvcTest;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.review.application.ReviewDetailSnapshot;
import com.sona.api.review.application.ReviewQueryService;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class ReviewDetailIntegrationTest extends AuthenticatedMockMvcTest {

    @Autowired
    ReviewQueryService reviewQueryService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    EntityManager entityManager;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    MockMvc mvc;

    @MockitoBean
    DocumentStorage storage;

    Long memberId;
    Long reviewId;

    @BeforeEach
    void createReview() {
        memberId = insertMember("review-detail-member");
        reviewId = jdbc.queryForObject("""
                insert into reviews (member_id, current_step, created_at, updated_at)
                values (?, 'ANSWER_APPROVE', timestamp '2026-11-25 10:00:00', timestamp '2026-11-28 10:30:00') returning id
                """, Long.class, memberId);
    }

    @Test
    void copiesReviewStateAndAllDocumentVersionsWithoutSerializingStoragePaths() {
        insertDocument("PRODUCT_GUIDE", 2, "guide-v2.pdf");
        Long firstGuide = insertDocument("PRODUCT_GUIDE", 1, "guide-v1.pdf");
        insertDocument("TERMS", 1, "terms.pdf");

        ReviewDetailSnapshot detail = reviewQueryService.getDetailSnapshot(memberId, reviewId);

        assertThat(detail.reviewId()).isEqualTo(reviewId);
        assertThat(detail.title()).isNull();
        assertThat(detail.status()).isEqualTo(ReviewStatus.IN_PROGRESS);
        assertThat(detail.currentStep()).isEqualTo(ReviewStep.ANSWER_APPROVE);
        assertThat(detail.createdAt()).isEqualTo(LocalDateTime.of(2026, 11, 25, 10, 0));
        assertThat(detail.updatedAt()).isEqualTo(LocalDateTime.of(2026, 11, 28, 10, 30));
        assertThat(detail.completedAt()).isNull();
        assertThat(detail.documents())
                .extracting(ReviewDetailSnapshot.DocumentMetadata::filename)
                .containsExactly("guide-v1.pdf", "guide-v2.pdf", "terms.pdf");
        assertThat(detail.documents().getFirst())
                .isEqualTo(new ReviewDetailSnapshot.DocumentMetadata(
                        firstGuide, DocumentType.PRODUCT_GUIDE, "guide-v1.pdf", 1L, "test/guide-v1.pdf"));
        JsonNode documentJson = objectMapper.valueToTree(detail.documents().getFirst());
        assertThat(documentJson.has("s3Path")).isFalse();
        assertThat(documentJson.has("fileSize")).isFalse();
    }

    @Test
    void returnsEmptyDocumentsAndTheStoredCompletionTimeForACompletedReview() {
        jdbc.update(
                "update reviews set status = 'COMPLETED', completed_at = timestamp '2026-11-28 11:00:00' where id = ?",
                reviewId);

        ReviewDetailSnapshot detail = reviewQueryService.getDetailSnapshot(memberId, reviewId);

        assertThat(detail.documents()).isEmpty();
        assertThat(detail.status()).isEqualTo(ReviewStatus.COMPLETED);
        assertThat(detail.completedAt()).isEqualTo(LocalDateTime.of(2026, 11, 28, 11, 0));
    }

    @Test
    void treatsMissingAndOtherMembersReviewsAsNotFound() {
        assertNotFound(insertMember("review-detail-other"), reviewId);
        assertNotFound(memberId, -1L);
    }

    @Test
    void returnsDocumentByteLengthsAndDoesNotExposeStorageKeys() throws Exception {
        Long guideId = insertDocument("PRODUCT_GUIDE", 2, "guide.pdf");
        Long termsId = insertDocument("TERMS", 1, "terms.pdf");
        when(storage.head(eq("test/guide.pdf"), any())).thenReturn(Optional.of(new Metadata(320, Optional.empty())));
        when(storage.head(eq("test/terms.pdf"), any())).thenReturn(Optional.of(new Metadata(0, Optional.empty())));

        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewId").value(reviewId))
                .andExpect(jsonPath("$.data.documents.length()").value(2))
                .andExpect(jsonPath("$.data.documents[0].documentId").value(guideId))
                .andExpect(jsonPath("$.data.documents[0].fileSize").value(320))
                .andExpect(jsonPath("$.data.documents[1].documentId").value(termsId))
                .andExpect(jsonPath("$.data.documents[1].fileSize").value(0))
                .andExpect(jsonPath("$.data.documents[0].s3Path").doesNotHaveJsonPath());
    }

    @Test
    void exposesAnalysisPhaseOnlyForAnActiveAttemptOfTheOwnedReview() throws Exception {
        jdbc.update("""
                UPDATE reviews SET current_step = 'ANALYZING', analysis_attempt_id = ?,
                    analysis_lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '2' MINUTE,
                    analysis_phase = 'REVIEWING_QUESTIONS'
                WHERE id = ?
                """, UUID.randomUUID(), reviewId);
        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("ANALYZING"))
                .andExpect(jsonPath("$.data.analysisPhase").value("REVIEWING_QUESTIONS"));
        mvc.perform(authenticatedDetail(insertMember("review-detail-other"))).andExpect(status().isNotFound());

        jdbc.update("""
                UPDATE reviews SET analysis_lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1' SECOND
                WHERE id = ?
                """, reviewId);
        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("ANALYZING"))
                .andExpect(jsonPath("$.data.analysisPhase").doesNotHaveJsonPath());
    }

    @Test
    void exposesOnlyConfirmedAnalysisFailureOnAnOwnedReviewAwaitingAnalysis() throws Exception {
        jdbc.update("UPDATE reviews SET current_step = 'DOC_UPLOAD' WHERE id = ?", reviewId);
        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.analysisStatus").doesNotHaveJsonPath());

        jdbc.update(
                "INSERT INTO review_analysis_jobs (id, review_id, state) VALUES (?, ?, 'FAILED')",
                UUID.randomUUID(),
                reviewId);
        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("DOC_UPLOAD"))
                .andExpect(jsonPath("$.data.analysisStatus").value("FAILED"));
        mvc.perform(authenticatedDetail(insertMember("other-analysis-owner"))).andExpect(status().isNotFound());

        jdbc.update("UPDATE reviews SET current_step = 'ANALYZING' WHERE id = ?", reviewId);
        entityManager.clear();
        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.analysisStatus").doesNotHaveJsonPath());

        jdbc.update("UPDATE review_analysis_jobs SET state = 'PENDING' WHERE review_id = ?", reviewId);
        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.analysisStatus").doesNotHaveJsonPath());
    }

    @Test
    void sendsNullActiveWorkWhenNothingIsRunning() throws Exception {
        Long finished = insertExperiment(null, 1, "COMPLETED");
        insertExperiment(finished, 2, "FAILED");
        insertManualJob(null, "끝난 질문", "SUCCEEDED");
        insertManualJob(null, "실패한 질문", "FAILED");

        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.activeExperiment").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.activeManualQuestionJob").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void exposesTheUnfinishedRerunWithItsGuideToTheOwnerOnly() throws Exception {
        insertDocument("PRODUCT_GUIDE", 1, "guide-v1.pdf");
        Long revisedGuide = insertDocument("PRODUCT_GUIDE", 2, "guide-v2.pdf");
        Long terms = insertDocument("TERMS", 1, "terms.pdf");
        Long parent = insertExperiment(null, 1, "COMPLETED");
        Long rerun = insertExperiment(parent, 2, "RUNNING");
        jdbc.update(
                "insert into experiment_documents (experiment_id, document_id) values (?, ?), (?, ?)",
                rerun,
                revisedGuide,
                rerun,
                terms);
        jdbc.update("update reviews set current_step = 'EXPERIMENT' where id = ?", reviewId);

        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("EXPERIMENT"))
                .andExpect(jsonPath("$.data.activeExperiment.experimentId").value(rerun))
                .andExpect(jsonPath("$.data.activeExperiment.experimentType").value("RERUN"))
                .andExpect(
                        jsonPath("$.data.activeExperiment.parentExperimentId").value(parent))
                .andExpect(jsonPath("$.data.activeExperiment.roundNumber").value(2))
                .andExpect(jsonPath("$.data.activeExperiment.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.activeExperiment.documentId").value(revisedGuide))
                .andExpect(jsonPath("$.data.activeExperiment.documentVersion").value(2));
        mvc.perform(authenticatedDetail(insertMember("review-detail-other")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.data").doesNotHaveJsonPath());
    }

    @Test
    void exposesTheInitialExperimentWithoutAParent() throws Exception {
        Long initial = insertExperiment(null, 1, "RUNNING");

        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.activeExperiment.experimentId").value(initial))
                .andExpect(jsonPath("$.data.activeExperiment.experimentType").value("INITIAL"))
                .andExpect(
                        jsonPath("$.data.activeExperiment.parentExperimentId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.activeExperiment.documentId").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void exposesEachWaitingManualQuestionJobWithItsText() throws Exception {
        for (String state : java.util.List.of("PENDING", "QUEUED", "RUNNING")) {
            jdbc.update("delete from manual_question_jobs where review_id = ?", reviewId);
            UUID job = insertManualJob(null, "입원일당은 얼마인가요?", state);

            mvc.perform(authenticatedDetail(memberId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.activeManualQuestionJob.jobId").value(job.toString()))
                    .andExpect(jsonPath("$.data.activeManualQuestionJob.status").value(state))
                    .andExpect(jsonPath("$.data.activeManualQuestionJob.questionId")
                            .value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.data.activeManualQuestionJob.questionText")
                            .value("입원일당은 얼마인가요?"));
        }
        mvc.perform(authenticatedDetail(insertMember("review-detail-other"))).andExpect(status().isNotFound());
    }

    @Test
    void rejectsNonOwnersBeforeRequestingStorageMetadata() throws Exception {
        insertDocument("TERMS", 1, "terms.pdf");
        mvc.perform(authenticatedDetail(insertMember("review-detail-other")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        verifyNoInteractions(storage);
    }

    @Test
    void returnsDetailWithUnknownSizeWhenStoredDocumentMetadataCannotBeRead() throws Exception {
        insertDocument("TERMS", 1, "terms.pdf");
        when(storage.head(eq("test/terms.pdf"), any()))
                .thenThrow(new StorageException(FailureReason.ACCESS_DENIED, null));

        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("ANSWER_APPROVE"))
                .andExpect(jsonPath("$.data.documents[0].fileSize").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void writesAllDetailTimestampsAtSecondPrecision() throws Exception {
        jdbc.update("""
                update reviews
                set status = 'COMPLETED',
                    created_at = timestamp '2026-11-25 10:00:00.012345',
                    updated_at = timestamp '2026-11-28 10:30:00.654321',
                    completed_at = timestamp '2026-11-29 11:00:00.123456'
                where id = ?
                """, reviewId);

        mvc.perform(authenticatedDetail(memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.createdAt").value(withZone("2026-11-25T10:00:00")))
                .andExpect(jsonPath("$.data.updatedAt").value(withZone("2026-11-28T10:30:00")))
                .andExpect(jsonPath("$.data.completedAt").value(withZone("2026-11-29T11:00:00")));
    }

    private MockHttpServletRequestBuilder authenticatedDetail(Long owner) {
        return get("/api/v1/reviews/{reviewId}", reviewId).cookie(accessCookie(owner));
    }

    private void assertNotFound(Long owner, Long id) {
        assertThatThrownBy(() -> reviewQueryService.getDetailSnapshot(owner, id))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    private Long insertMember(String employeeNumber) {
        return jdbc.queryForObject(
                "insert into members (employee_number, name, password_hash) values (?, 'test', 'unused') returning id",
                Long.class,
                employeeNumber);
    }

    private Long insertDocument(String type, long version, String filename) {
        return jdbc.queryForObject(
                "insert into documents (review_id, document_type, version, original_filename, s3_path) values (?, ?, ?, ?, ?) returning id",
                Long.class,
                reviewId,
                type,
                version,
                filename,
                "test/" + filename);
    }

    private Long insertExperiment(Long parentId, int round, String status) {
        return jdbc.queryForObject(
                "insert into experiments (review_id, parent_experiment_id, round_number, status) values (?, ?, ?, ?) returning id",
                Long.class,
                reviewId,
                parentId,
                round,
                status);
    }

    private UUID insertManualJob(Long questionId, String text, String state) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into manual_question_jobs (id, review_id, member_id, target_question_id, question_text, review_updated_at, state)
                values (?, ?, ?, ?, ?, CURRENT_TIMESTAMP, ?)
                """, id, reviewId, memberId, questionId, text, state);
        return id;
    }

    /** 응답 시각은 JVM 시간대 오프셋을 붙여 보낸다 (이슈 #136) */
    private static String withZone(String localDateTime) {
        return java.time.LocalDateTime.parse(localDateTime)
                .atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX"));
    }
}
