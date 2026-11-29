package com.sona.api.document.application.analysis;

import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class ReviewAnalysisService {
    private final ReviewRepository reviews;
    private final DocumentRepository documents;
    private final ReviewPdfExtractor extractor;
    private final TransactionTemplate stateChange;

    public ReviewAnalysisService(
            ReviewRepository reviews,
            DocumentRepository documents,
            PlatformTransactionManager transactions,
            ReviewPdfExtractor extractor) {
        this.reviews = reviews;
        this.documents = documents;
        this.extractor = extractor;
        this.stateChange = new TransactionTemplate(transactions);
        this.stateChange.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.stateChange.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // Internal preparation stops before question generation and leaves the review available for another attempt.
    public ReviewPdfExtractor.Result prepare(Long memberId, Long reviewId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Review analysis must run outside a transaction");
        }
        var keys = stateChange.execute(status -> reserve(memberId, reviewId));
        Throwable extractionFailure = null;
        try {
            return extractor.extract(keys.terms(), keys.productGuide());
        } catch (RuntimeException | Error failure) {
            extractionFailure = failure;
            throw failure;
        } finally {
            release(memberId, reviewId, extractionFailure);
        }
    }

    private DocumentKeys reserve(Long memberId, Long reviewId) {
        var review = lockOwnedReview(memberId, reviewId);
        if (review.isAnalyzing()) {
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }
        if (review.getStatus() != ReviewStatus.IN_PROGRESS || review.getCurrentStep() != ReviewStep.DOC_UPLOAD) {
            throw new BusinessException(ErrorCode.INVALID_REVIEW_STATUS);
        }
        var keys = new DocumentKeys(key(reviewId, DocumentType.TERMS), key(reviewId, DocumentType.PRODUCT_GUIDE));
        review.moveTo(ReviewStep.ANALYZING);
        return keys;
    }

    private void release(Long memberId, Long reviewId, Throwable extractionFailure) {
        // Restore the interrupt flag after the recovery transaction has had a chance to run.
        boolean interrupted = Thread.interrupted();
        try {
            stateChange.executeWithoutResult(status -> {
                var review = lockOwnedReview(memberId, reviewId);
                if (review.isAnalyzing()) {
                    review.moveTo(ReviewStep.DOC_UPLOAD);
                }
            });
        } catch (RuntimeException recoveryFailure) {
            if (extractionFailure != null) {
                recoveryFailure.addSuppressed(extractionFailure);
            }
            throw recoveryFailure;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Review lockOwnedReview(Long memberId, Long reviewId) {
        return reviews.lockOwnedForAnalysis(reviewId, memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private String key(Long reviewId, DocumentType type) {
        return documents
                .findTopByReviewIdAndDocumentTypeOrderByVersionDesc(reviewId, type)
                .orElseThrow(() -> new BusinessException(ErrorCode.REQUIRED_DOCUMENT_MISSING))
                .getS3Path();
    }

    private record DocumentKeys(String terms, String productGuide) {}
}
