package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sona.api.document.domain.*;
import com.sona.api.global.error.*;
import com.sona.api.review.domain.*;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ReviewAnalysisPreparationUnitTest {
    private final ReviewRepository reviews = mock(ReviewRepository.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final ReviewProductAnalyzer extractor = mock(ReviewProductAnalyzer.class);
    private final PlatformTransactionManager transaction = mock(PlatformTransactionManager.class);
    private final ReviewAnalysisService service = new ReviewAnalysisService(reviews, documents, transaction, extractor);
    private final Review review = Review.builder().title("Policy review").build();

    @Test
    void reservesBeforeExtractingAndReleasesAfterSuccessfulPreparation() {
        documentsReady();
        var output = new ProductAnalysis("policy", List.of("sample"), List.of(), List.of(), List.of());
        when(extractor.analyze("terms.pdf", "guide.pdf")).thenAnswer(call -> {
            assertThat(review.getCurrentStep()).isEqualTo(ReviewStep.ANALYZING);
            verify(transaction).commit(any());
            return output;
        });

        assertThat(service.prepare(7L, 12L)).isSameAs(output);
        assertThat(review.getCurrentStep()).isEqualTo(ReviewStep.DOC_UPLOAD);
        verify(transaction, times(2)).commit(any());
    }

    @Test
    void releasesInterruptedExtractionAndRestoresInterruptFlag() {
        documentsReady();
        var failure = new IllegalStateException("extraction failed");
        when(extractor.analyze("terms.pdf", "guide.pdf")).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            throw failure;
        });
        try {
            assertThatThrownBy(() -> service.prepare(7L, 12L)).isSameAs(failure);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(review.getCurrentStep()).isEqualTo(ReviewStep.DOC_UPLOAD);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void surfacesRecoveryFailureWithOriginalFailureAttached() {
        documentsReady();
        when(reviews.lockOwnedForAnalysis(12L, 7L)).thenReturn(Optional.of(review), Optional.empty());
        var original = new IllegalStateException("extraction failed");
        when(extractor.analyze("terms.pdf", "guide.pdf")).thenThrow(original);

        assertThatThrownBy(() -> service.prepare(7L, 12L)).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(failure.getSuppressed()).containsExactly(original);
        });
        verify(transaction).rollback(any());
    }

    @Test
    void refusesBusyWrongStageAndMissingDocumentWithoutInvokingExtractor() {
        when(transaction.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(reviews.lockOwnedForAnalysis(12L, 7L)).thenReturn(Optional.of(review));
        review.moveTo(ReviewStep.ANALYZING);
        assertRejected(ErrorCode.REVIEW_PROCESSING);
        review.moveTo(ReviewStep.QUESTION_SELECT);
        assertRejected(ErrorCode.INVALID_REVIEW_STATUS);
        review.moveTo(ReviewStep.DOC_UPLOAD);
        assertRejected(ErrorCode.REQUIRED_DOCUMENT_MISSING);

        verifyNoInteractions(extractor);
        assertThat(review.getCurrentStep()).isEqualTo(ReviewStep.DOC_UPLOAD);
    }

    private void assertRejected(ErrorCode code) {
        assertThatThrownBy(() -> service.prepare(7L, 12L))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
    }

    private void documentsReady() {
        when(transaction.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(reviews.lockOwnedForAnalysis(12L, 7L)).thenReturn(Optional.of(review));
        setDocument(DocumentType.TERMS, "terms.pdf");
        setDocument(DocumentType.PRODUCT_GUIDE, "guide.pdf");
    }

    private void setDocument(DocumentType type, String key) {
        var doc = mock(Document.class);
        when(doc.getS3Path()).thenReturn(key);
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(12L, type))
                .thenReturn(Optional.of(doc));
    }
}
