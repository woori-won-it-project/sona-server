package com.sona.api.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentStorage.FailureReason;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.global.auth.AuthenticatedMockMvcTest;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class ReviewDeletionIntegrationTest extends AuthenticatedMockMvcTest {

    private static final String PATH = "/api/v1/reviews/{reviewId}";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @MockitoBean
    DocumentStorage storage;

    private Long owner;
    private Long other;
    private Long reviewId;

    @BeforeEach
    void seedReview() {
        owner = insertMember();
        other = insertMember();
        reviewId = insertReview(owner);
    }

    @AfterEach
    void removeTestRows() {
        jdbc.update("delete from reviews where member_id in (?, ?)", owner, other);
        jdbc.update("delete from members where id in (?, ?)", owner, other);
    }

    @Test
    void rejectsAnonymousMissingAndOtherMembersReviews() throws Exception {
        mvc.perform(delete(PATH, reviewId))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(authenticatedDelete(other, reviewId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(authenticatedDelete(owner, -1L))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        assertThat(reviewExistsFromAnotherConnection()).isTrue();
        verifyNoInteractions(storage);
    }

    @Test
    void rejectsAuthenticatedDeleteWithoutCsrfAndPreservesReview() throws Exception {
        mvc.perform(delete(PATH, reviewId).cookie(accessCookie(owner)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_CSRF_TOKEN"));
        assertThat(reviewExistsFromAnotherConnection()).isTrue();
        verifyNoInteractions(storage);
    }

    @Test
    void rejectsCompletedReviews() throws Exception {
        jdbc.update("update reviews set status = 'COMPLETED' where id = ?", reviewId);
        mvc.perform(authenticatedDelete(owner, reviewId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_STATUS"));
        assertThat(reviewExistsFromAnotherConnection()).isTrue();
        verifyNoInteractions(storage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ANALYZING", "EXPERIMENT"})
    void rejectsReviewsBeingProcessed(String step) throws Exception {
        jdbc.update("update reviews set current_step = ? where id = ?", step, reviewId);
        if ("EXPERIMENT".equals(step)) {
            jdbc.update("insert into experiments(review_id, status) values (?, 'RUNNING')", reviewId);
        }
        mvc.perform(authenticatedDelete(owner, reviewId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_PROCESSING"))
                .andExpect(jsonPath("$.message").value("분석 또는 실험이 진행 중입니다."));
        assertThat(reviewExistsFromAnotherConnection()).isTrue();
        verifyNoInteractions(storage);
    }

    @Test
    void hardDeletesOwnedReviewAndCascadesBeforeCleaningAllUnsharedS3Keys() throws Exception {
        String termsKey = "test/review-delete/terms.pdf";
        String guideV1 = "test/review-delete/guide-v1.pdf";
        String guideV2 = "test/review-delete/guide-v2.pdf";
        String sharedKey = "test/review-delete/shared.pdf";
        insertDocument(reviewId, "TERMS", 1, termsKey);
        insertDocument(reviewId, "PRODUCT_GUIDE", 1, guideV1);
        insertDocument(reviewId, "PRODUCT_GUIDE", 2, guideV2);
        insertDocument(reviewId, "SPECIAL_TERMS", 1, sharedKey);
        Long otherReviewId = insertReview(other);
        insertDocument(otherReviewId, "TERMS", 1, sharedKey);
        jdbc.update(
                "insert into questions(review_id, source_type, question_text) values (?, 'MANUAL', 'test')", reviewId);
        jdbc.update("insert into experiments(review_id, status) values (?, 'COMPLETED')", reviewId);

        doAnswer(invocation -> {
                    assertThat(reviewExistsFromAnotherConnection()).isFalse();
                    return null;
                })
                .when(storage)
                .delete(termsKey);

        mvc.perform(authenticatedDelete(owner, reviewId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("검수가 삭제되었습니다."));

        assertReviewAndChildrenDeleted();
        assertThat(jdbc.queryForObject("select count(*) from reviews where id = ?", Integer.class, otherReviewId))
                .isEqualTo(1);
        verify(storage).delete(termsKey);
        verify(storage).delete(guideV1);
        verify(storage).delete(guideV2);
        verify(storage, never()).delete(sharedKey);
    }

    @Test
    void recordsFailedS3KeyAndContinuesCleaningOtherObjects(CapturedOutput output) throws Exception {
        String failedKey = "test/review-delete/failed.pdf";
        String remainingKey = "test/review-delete/another.pdf";
        insertDocument(reviewId, "TERMS", 1, failedKey);
        insertDocument(reviewId, "PRODUCT_GUIDE", 1, remainingKey);
        var firstFailedKey = new AtomicReference<String>();
        doAnswer(invocation -> {
                    if (firstFailedKey.compareAndSet(null, invocation.getArgument(0))) {
                        throw new StorageException(FailureReason.FAILED, null);
                    }
                    return null;
                })
                .when(storage)
                .delete(anyString());

        mvc.perform(authenticatedDelete(owner, reviewId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("검수가 삭제되었습니다."));

        assertThat(reviewExistsFromAnotherConnection()).isFalse();
        verify(storage).delete(failedKey);
        verify(storage).delete(remainingKey);
        assertThat(output).contains("검수 문서 S3 정리 실패", firstFailedKey.get(), "reason=FAILED");
    }

    @Test
    void concurrentDeletesCleanTheSameReviewOnlyOnce() throws Exception {
        String key = "test/review-delete/concurrent.pdf";
        insertDocument(reviewId, "TERMS", 1, key);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> deleteWhenReleased(start));
            var second = executor.submit(() -> deleteWhenReleased(start));
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 404);
        }
        verify(storage).delete(key);
    }

    private int deleteWhenReleased(CountDownLatch start) throws Exception {
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Concurrent delete did not start");
        }
        return mvc.perform(authenticatedDelete(owner, reviewId))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private MockHttpServletRequestBuilder authenticatedDelete(Long memberId, Long id) {
        return withCsrf(delete(PATH, id).cookie(accessCookie(memberId)));
    }

    private Long insertMember() {
        return jdbc.queryForObject(
                "insert into members(employee_number, name, password_hash) values (?, 'test', 'unused') returning id",
                Long.class,
                "delete-" + UUID.randomUUID().toString().substring(0, 12));
    }

    private Long insertReview(Long memberId) {
        return jdbc.queryForObject("insert into reviews(member_id) values (?) returning id", Long.class, memberId);
    }

    private void insertDocument(Long id, String type, long version, String key) {
        jdbc.update(
                "insert into documents(review_id, document_type, version, original_filename, s3_path) values (?, ?, ?, 'test.pdf', ?)",
                id,
                type,
                version,
                key);
    }

    private boolean reviewExistsFromAnotherConnection() throws SQLException {
        try (var connection = dataSource.getConnection();
                var statement = connection.prepareStatement("select 1 from reviews where id = ?")) {
            statement.setLong(1, reviewId);
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private void assertReviewAndChildrenDeleted() throws SQLException {
        assertThat(reviewExistsFromAnotherConnection()).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from documents where review_id = ?", Integer.class, reviewId))
                .isZero();
        assertThat(jdbc.queryForObject("select count(*) from questions where review_id = ?", Integer.class, reviewId))
                .isZero();
        assertThat(jdbc.queryForObject("select count(*) from experiments where review_id = ?", Integer.class, reviewId))
                .isZero();
    }
}
