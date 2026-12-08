package com.sona.api.document.application;

import com.sona.api.document.application.DocumentRegistrationService.PdfUpload;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewStep;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 10 수정본 등록 (이슈 #90). 첫 실험이 끝난 검수에 고친 상품설명서를 새 버전으로 올린다.
 *
 * <p>약관·문항·페르소나는 그대로이고 상품설명서만 V2, V3 ... 로 쌓는다. 페르소나가 읽을 글은 재실험을 시작할 때
 * {@code GuideTextPreparer} 가 이전 버전과 같은 쪽 번호로 만든다. 파일 업로드 중에는 DB 트랜잭션을 열지 않는다.
 */
@Slf4j
@Service
public class RevisedDocumentService {

    private final ObjectProvider<DocumentStorage> storages;
    private final ReviewFinder reviewFinder;
    private final DocumentRepository documents;
    private final ExperimentRepository experiments;
    private final DocumentProductCheck productCheck;
    private final TransactionTemplate transaction;
    private final String keyPrefix;

    public RevisedDocumentService(
            ObjectProvider<DocumentStorage> storages,
            ReviewFinder reviewFinder,
            DocumentRepository documents,
            ExperimentRepository experiments,
            DocumentProductCheck productCheck,
            PlatformTransactionManager transactionManager,
            @Value("${SONA_DOCUMENT_S3_PREFIX:}") String keyPrefix) {
        this.storages = storages;
        this.reviewFinder = reviewFinder;
        this.documents = documents;
        this.experiments = experiments;
        this.productCheck = productCheck;
        this.transaction = new TransactionTemplate(transactionManager);
        this.keyPrefix = keyPrefix;
    }

    public RevisedDocument register(Long memberId, Long reviewId, PdfUpload pdf, byte[] bytes) {
        return register(memberId, reviewId, null, pdf, bytes);
    }

    /**
     * @param parentExperimentId 이 수정본으로 시작할 재실험의 기준 실험. 주면 문서를 저장하기 전에 기준이 될 수 있는지 먼저 본다.
     *     재실험 시작이 거절될 문서를 새 버전으로 남기지 않으려는 것이다 (이슈 #215)
     */
    public RevisedDocument register(
            Long memberId, Long reviewId, Long parentExperimentId, PdfUpload pdf, byte[] bytes) {
        DocumentStorage storage = storages.getIfAvailable();
        if (storage == null) {
            throw new BusinessException(ErrorCode.STORAGE_UNAVAILABLE);
        }
        long current = transaction.execute(status -> {
            checkParent(reviewId, parentExperimentId);
            return checkAndCurrentVersion(memberId, reviewId);
        });
        // 글자를 뽑을 수 없는 PDF 는 올리기 전에 거른다 (재실험에서 실패하지 않게)
        GuidePdfText.pages(bytes);
        // 수정본이 기존 약관과 같은 상품인지 확인한다 (이슈 #126)
        productCheck.check(reviewId, () -> openTerms(storage, reviewId), () -> new ByteArrayInputStream(bytes));

        long version = current + 1;
        String key = keyPrefix + "review-documents/" + UUID.randomUUID() + "/product-guide-v" + version + ".pdf";
        try {
            storage.put(key, pdf.contentLength(), UUID.randomUUID().toString(), pdf.source());
        } catch (StorageException failure) {
            throw internalError(failure);
        }
        try {
            return transaction.execute(status -> save(memberId, reviewId, current, version, key, pdf));
        } catch (RuntimeException failure) {
            delete(storage, key);
            throw failure;
        }
    }

    private InputStream openTerms(DocumentStorage storage, Long reviewId) throws IOException {
        String key = documents
                .findTopByReviewIdAndDocumentTypeOrderByVersionDesc(reviewId, DocumentType.TERMS)
                .map(Document::getS3Path)
                .orElseThrow(() -> new IOException("검수에 약관이 없습니다"));
        return storage.get(key).orElseThrow(() -> new IOException("저장소에 약관이 없습니다"));
    }

    /** 재실험 기준은 이 검수의 완료 실험이어야 한다 ({@code ExperimentService.rerunParent} 와 같은 조건) */
    private void checkParent(Long reviewId, Long parentExperimentId) {
        if (parentExperimentId == null) {
            return;
        }
        boolean valid = experiments
                .findById(parentExperimentId)
                .filter(e -> e.getReview().getId().equals(reviewId) && e.getStatus() == ExperimentStatus.COMPLETED)
                .isPresent();
        if (!valid) {
            throw new BusinessException(ErrorCode.INVALID_PARENT_EXPERIMENT);
        }
    }

    private long checkAndCurrentVersion(Long memberId, Long reviewId) {
        reviewFinder.getOwned(memberId, reviewId);
        if (experiments.existsByReviewIdAndStatus(reviewId, ExperimentStatus.RUNNING)) {
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }
        // 첫 실험이 끝나야 수정본을 올린다. 그 전에는 처음 등록한 문서로 진행한다
        if (!experiments.existsByReviewIdAndStatus(reviewId, ExperimentStatus.COMPLETED)) {
            throw new BusinessException(ErrorCode.INVALID_REVIEW_STATUS);
        }
        return documents
                .findTopByReviewIdAndDocumentTypeOrderByVersionDesc(reviewId, DocumentType.PRODUCT_GUIDE)
                .map(Document::getVersion)
                .orElseThrow(() -> new BusinessException(ErrorCode.REQUIRED_DOCUMENT_MISSING));
    }

    private RevisedDocument save(Long memberId, Long reviewId, long current, long version, String key, PdfUpload pdf) {
        Review review = reviewFinder.getOwned(memberId, reviewId);
        // 업로드하는 사이에 다른 요청이 먼저 올렸으면 버전이 겹치지 않게 거절한다
        if (checkAndCurrentVersion(memberId, reviewId) != current) {
            throw new BusinessException(ErrorCode.REVIEW_PROCESSING);
        }
        Document document = documents.save(Document.builder()
                .review(review)
                .documentType(DocumentType.PRODUCT_GUIDE)
                .version(version)
                .originalFilename(pdf.filename())
                .s3Path(key)
                .build());
        review.moveTo(ReviewStep.REUPLOAD);
        documents.flush();
        return new RevisedDocument(
                reviewId,
                document.getId(),
                document.getDocumentType(),
                document.getOriginalFilename(),
                document.getVersion(),
                pdf.contentLength(),
                review.getCurrentStep());
    }

    private void delete(DocumentStorage storage, String key) {
        try {
            storage.delete(key);
        } catch (StorageException | RuntimeException failure) {
            log.warn("수정본 객체 재확인 필요 key={}", key, failure);
        }
    }

    private static BusinessException internalError(IOException failure) {
        var exception = new BusinessException(ErrorCode.INTERNAL_ERROR);
        exception.initCause(failure);
        return exception;
    }

    public record RevisedDocument(
            Long reviewId,
            Long documentId,
            DocumentType documentType,
            String filename,
            Long version,
            long fileSize,
            ReviewStep currentStep) {}
}
