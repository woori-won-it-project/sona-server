package com.sona.api.review.application;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStatus;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewDeletionService {

    private final ReviewRepository reviews;
    private final ExperimentRepository experiments;
    private final ObjectProvider<DocumentStorage> storageProvider;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteOwned(Long memberId, Long reviewId) {
        var review = reviews.findOwnedForDeletion(memberId, reviewId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (review.getStatus() != ReviewStatus.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.INVALID_REVIEW_STATUS);
        }
        if (review.isAnalyzing() || experiments.existsByReviewIdAndStatus(reviewId, ExperimentStatus.RUNNING)) {
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }

        List<String> keys = reviews.findUnsharedDocumentKeys(reviewId);
        if (!keys.isEmpty()) {
            DocumentStorage storage = storageProvider.getIfAvailable();
            if (storage == null) {
                throw new BusinessException(ErrorCode.STORAGE_UNAVAILABLE);
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    deleteObjects(reviewId, keys, storage);
                }
            });
        }

        reviews.delete(review);
    }

    private void deleteObjects(Long reviewId, List<String> keys, DocumentStorage storage) {
        for (String key : keys) {
            try {
                storage.delete(key);
            } catch (StorageException failure) {
                log.warn("검수 문서 S3 정리 실패 reviewId={} key={} reason={}", reviewId, key, failure.reason());
            } catch (RuntimeException failure) {
                log.warn(
                        "검수 문서 S3 정리 실패 reviewId={} key={} reason={}",
                        reviewId,
                        key,
                        failure.getClass().getSimpleName());
            }
        }
    }
}
