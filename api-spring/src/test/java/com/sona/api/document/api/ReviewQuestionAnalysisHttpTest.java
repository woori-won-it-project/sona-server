package com.sona.api.document.api;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.analysis.ReviewQuestionAnalysis;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.auth.AuthenticatedMockMvcTest;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.review.application.ReviewDetailSnapshot;
import com.sona.api.review.application.ReviewQueryService;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
        properties = {
            "spring.datasource.url=jdbc:h2:mem:sona-analysis-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=false",
            "spring.sql.init.mode=always",
            "spring.sql.init.schema-locations=classpath:mock/schema.sql"
        })
@ActiveProfiles("test")
class ReviewQuestionAnalysisHttpTest extends AuthenticatedMockMvcTest {
    private static final String ANALYSIS = "/api/v1/reviews/{reviewId}/analysis";

    @Autowired
    MockMvc mvc;

    @MockitoBean
    ReviewQuestionAnalysis analysis;

    @MockitoBean
    ReviewQueryService reviewQuery;

    @MockitoBean
    DocumentStorage storage;

    @Test
    void returnsOnlyTheAcceptedReviewState() throws Exception {
        mvc.perform(withCsrf(post(ANALYSIS, 15L).cookie(accessCookie(7L))))
                .andExpect(status().isAccepted())
                .andExpect(content().json("""
                                {"data":{"reviewId":15,"currentStep":"ANALYZING"}}
                                """, JsonCompareMode.STRICT));

        verify(analysis).submit(7L, 15L);
    }

    @Test
    void returnsTheAnalysisErrorWhenAnalysisIsUnavailable() throws Exception {
        doThrow(new BusinessException(ErrorCode.AI_CALL_FAILED)).when(analysis).submit(7L, 15L);

        mvc.perform(withCsrf(post(ANALYSIS, 15L).cookie(accessCookie(7L))))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("AI_CALL_FAILED"));
    }

    @Test
    void returnsServiceUnavailableWhenTheExecutorIsFull() throws Exception {
        doThrow(new BusinessException(ErrorCode.REVIEW_ANALYSIS_BUSY))
                .when(analysis)
                .submit(7L, 15L);

        mvc.perform(withCsrf(post(ANALYSIS, 15L).cookie(accessCookie(7L))))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("REVIEW_ANALYSIS_BUSY"));
    }

    @Test
    void detailReturnsRecoveryStateAndDocumentListWhenMetadataIsUnavailable() throws Exception {
        var timestamp = LocalDateTime.of(2026, 12, 2, 12, 0);
        when(reviewQuery.getDetailSnapshot(7L, 15L))
                .thenReturn(new ReviewDetailSnapshot(
                        15L,
                        "review",
                        ReviewStatus.IN_PROGRESS,
                        ReviewStep.DOC_UPLOAD,
                        List.of(
                                new ReviewDetailSnapshot.DocumentMetadata(
                                        1L, DocumentType.TERMS, "terms.pdf", 1L, "terms"),
                                new ReviewDetailSnapshot.DocumentMetadata(
                                        2L, DocumentType.PRODUCT_GUIDE, "guide.pdf", 1L, "guide"),
                                new ReviewDetailSnapshot.DocumentMetadata(
                                        3L, DocumentType.SPECIAL_TERMS, "extra.pdf", 1L, "extra")),
                        timestamp,
                        timestamp,
                        null,
                        null,
                        false,
                        null,
                        null));
        when(storage.head(eq("terms"), any(Duration.class)))
                .thenThrow(new DocumentStorage.StorageException(
                        DocumentStorage.FailureReason.FAILED, new SocketTimeoutException()));
        when(storage.head(eq("guide"), any(Duration.class)))
                .thenReturn(Optional.of(new DocumentStorage.Metadata(120, Optional.empty())));
        when(storage.head(eq("extra"), any(Duration.class))).thenReturn(Optional.empty());

        mvc.perform(get("/api/v1/reviews/{reviewId}", 15L).cookie(accessCookie(7L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("DOC_UPLOAD"))
                .andExpect(jsonPath("$.data.analysisPhase").doesNotExist())
                .andExpect(jsonPath("$.data.documents.length()").value(3))
                .andExpect(jsonPath("$.data.documents[0].fileSize").value(nullValue()))
                .andExpect(jsonPath("$.data.documents[1].fileSize").value(120))
                .andExpect(jsonPath("$.data.documents[2].fileSize").value(nullValue()));
    }
}
