package com.sona.api.review.application;

import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.application.ActiveExperimentQuery;
import com.sona.api.question.application.ManualQuestionJobService;
import com.sona.api.review.domain.AnalysisPhase;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.util.EnumSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ReviewQueryService {

    private final ReviewRepository reviewRepository;
    private final ReviewFinder reviewFinder;
    private final DocumentRepository documentRepository;
    private final ActiveExperimentQuery activeExperimentQuery;
    private final ManualQuestionJobService manualQuestionJobService;

    @Transactional(readOnly = true)
    public List<ReviewRepository.ListItem> list(Long memberId, ReviewStatus status, Limit limit) {
        EnumSet<ReviewStatus> statuses = status == null ? EnumSet.allOf(ReviewStatus.class) : EnumSet.of(status);
        return reviewRepository.findListItems(memberId, statuses, DocumentType.PRODUCT_GUIDE, limit);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReviewDetailSnapshot getDetailSnapshot(Long memberId, Long reviewId) {
        Review review = reviewFinder.getOwned(memberId, reviewId);
        List<ReviewDetailSnapshot.DocumentMetadata> documents =
                documentRepository.findByReviewIdOrderByDocumentTypeAscVersionAsc(reviewId).stream()
                        .map(ReviewDetailSnapshot.DocumentMetadata::from)
                        .toList();
        return new ReviewDetailSnapshot(
                review.getId(),
                review.getTitle(),
                review.getStatus(),
                review.getCurrentStep(),
                documents,
                review.getCreatedAt(),
                review.getUpdatedAt(),
                review.getCompletedAt(),
                review.isAnalyzing()
                        ? reviewRepository
                                .findActiveAnalysisPhase(reviewId)
                                .map(AnalysisPhase::valueOf)
                                .orElse(null)
                        : null,
                review.getStatus() == ReviewStatus.IN_PROGRESS
                        && review.getCurrentStep() == ReviewStep.DOC_UPLOAD
                        && reviewRepository.hasFailedAnalysisJob(reviewId),
                // 진행 화면 복원용: 끝나지 않은 실험과 직접 작성 질문 작업 (소유 확인은 위 getOwned)
                activeExperimentQuery.find(reviewId).orElse(null),
                manualQuestionJobService.active(memberId, reviewId).orElse(null));
    }
}
