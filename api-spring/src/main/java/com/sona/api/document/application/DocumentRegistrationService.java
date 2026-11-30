package com.sona.api.document.application;

import com.sona.api.document.application.DocumentStorage.FailureReason;
import com.sona.api.document.application.DocumentStorage.StorageException;
import com.sona.api.document.application.DocumentStorage.UploadSource;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.member.domain.MemberRepository;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
public class DocumentRegistrationService {

    private final DocumentStorage storage;
    private final MemberRepository members;
    private final ReviewRepository reviews;
    private final DocumentRepository documents;
    private final TransactionTemplate transaction;
    private final String keyPrefix;

    public DocumentRegistrationService(
            DocumentStorage storage,
            MemberRepository members,
            ReviewRepository reviews,
            DocumentRepository documents,
            PlatformTransactionManager transactionManager,
            String keyPrefix) {
        this.storage = storage;
        this.members = members;
        this.reviews = reviews;
        this.documents = documents;
        this.transaction = new TransactionTemplate(transactionManager);
        if (!keyPrefix.isEmpty() && (keyPrefix.startsWith("/") || !keyPrefix.endsWith("/"))) {
            throw new IllegalArgumentException("객체 키 접두사는 슬래시로 끝나는 상대 경로여야 합니다.");
        }
        this.keyPrefix = keyPrefix;
    }

    /** 인증된 회원 ID와 형식 검증을 끝낸 두 PDF를 받는다. 호출하는 쪽에서 DB 트랜잭션을 열지 않는다. */
    public Registration register(Long memberId, PdfUpload terms, PdfUpload productGuide) {
        Objects.requireNonNull(memberId);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("문서 업로드는 DB 트랜잭션 밖에서 실행해야 합니다.");
        }
        String directory = keyPrefix + "review-documents/" + UUID.randomUUID() + "/";
        List<PendingDocument> pending = List.of(
                new PendingDocument(DocumentType.TERMS, directory + "terms.pdf", terms),
                new PendingDocument(DocumentType.PRODUCT_GUIDE, directory + "product-guide.pdf", productGuide));
        List<PendingDocument> uploaded = new ArrayList<>(pending.size());
        try {
            for (PendingDocument document : pending) {
                upload(document);
                uploaded.add(document);
            }
        } catch (RuntimeException failure) {
            uploaded.reversed().forEach(this::delete);
            throw failure;
        }

        var write = new WriteCompletion();
        try {
            return transaction.execute(status -> {
                TransactionSynchronizationManager.registerSynchronization(write);
                write.started = true;
                Registration result = save(memberId, pending, productGuide.filename());
                write.preparedToCommit = true;
                return result;
            });
        } catch (RuntimeException failure) {
            if (write.canDelete(failure)) {
                uploaded.reversed().forEach(this::delete);
            } else {
                uploaded.forEach(document -> report(document, "DB_COMPLETION_UNCERTAIN"));
            }
            if (failure instanceof BusinessException businessFailure) {
                throw businessFailure;
            }
            throw internalError(failure);
        }
    }

    private Registration save(Long memberId, List<PendingDocument> pending, String title) {
        var member = members.findById(memberId).orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED));
        Review review =
                reviews.save(Review.builder().member(member).title(title).build());
        List<RegisteredDocument> registered = new ArrayList<>(pending.size());
        for (PendingDocument upload : pending) {
            Document document = documents.save(Document.builder()
                    .review(review)
                    .documentType(upload.type())
                    .version(1L)
                    .originalFilename(upload.pdf().filename())
                    .s3Path(upload.key())
                    .build());
            registered.add(new RegisteredDocument(
                    document.getId(),
                    document.getDocumentType(),
                    document.getOriginalFilename(),
                    document.getVersion(),
                    upload.pdf().contentLength()));
        }
        documents.flush();
        return new Registration(
                review.getId(),
                review.getTitle(),
                review.getStatus(),
                review.getCurrentStep(),
                List.copyOf(registered));
    }

    private void upload(PendingDocument document) {
        try {
            storage.put(
                    document.key(),
                    document.pdf().contentLength(),
                    document.marker(),
                    document.pdf().source());
        } catch (StorageException failure) {
            if (failure.reason() == FailureReason.OUTCOME_UNKNOWN) {
                compensateUnknownUpload(document);
            }
            throw internalError(failure);
        } catch (RuntimeException failure) {
            compensateUnknownUpload(document);
            throw internalError(failure);
        }
    }

    private void compensateUnknownUpload(PendingDocument document) {
        try {
            var marker = storage.head(document.key()).flatMap(DocumentStorage.Metadata::uploadMarker);
            if (marker.filter(document.marker()::equals).isPresent()) {
                delete(document);
            } else {
                report(document, "PUT_OWNERSHIP_UNCONFIRMED");
            }
        } catch (StorageException | RuntimeException failure) {
            report(document, "HEAD_" + failureReason(failure));
        }
    }

    private void delete(PendingDocument document) {
        try {
            storage.delete(document.key());
        } catch (StorageException | RuntimeException failure) {
            report(document, "DELETE_" + failureReason(failure));
        }
    }

    private String failureReason(Exception failure) {
        return failure instanceof StorageException storageFailure
                ? storageFailure.reason().name()
                : "UNEXPECTED";
    }

    private void report(PendingDocument document, String reason) {
        log.warn("문서 객체 재확인 필요 key={} marker={} reason={}", document.key(), document.marker(), reason);
    }

    private BusinessException internalError(Exception failure) {
        var exception = new BusinessException(ErrorCode.INTERNAL_ERROR);
        exception.initCause(failure);
        return exception;
    }

    private record PendingDocument(DocumentType type, String key, String marker, PdfUpload pdf) {
        private PendingDocument(DocumentType type, String key, PdfUpload pdf) {
            this(type, key, UUID.randomUUID().toString(), Objects.requireNonNull(pdf));
        }
    }

    private static final class WriteCompletion implements TransactionSynchronization {
        private boolean started;
        private boolean preparedToCommit;
        private int status = STATUS_UNKNOWN;

        @Override
        public void afterCompletion(int status) {
            this.status = status;
        }

        private boolean canDelete(RuntimeException failure) {
            // 커밋 단계 예외에서는 명시적인 롤백을 보고받은 경우에만 바로 삭제한다.
            return !started
                    || (status == STATUS_ROLLED_BACK
                            && (!preparedToCommit || failure instanceof UnexpectedRollbackException));
        }
    }

    /** 호출자는 문서 파서가 검증한 파일에 대해 다시 열 수 있는 원본 스트림을 제공한다. */
    public record PdfUpload(String filename, long contentLength, UploadSource source) {
        public PdfUpload {
            Objects.requireNonNull(filename);
            Objects.requireNonNull(source);
            if (filename.isBlank() || contentLength <= 0) {
                throw new IllegalArgumentException("이름과 내용이 있는 문서가 필요합니다.");
            }
        }
    }

    public record Registration(
            Long reviewId,
            String title,
            ReviewStatus status,
            ReviewStep currentStep,
            List<RegisteredDocument> documents) {}

    public record RegisteredDocument(
            Long documentId, DocumentType documentType, String filename, Long version, long fileSize) {}
}
