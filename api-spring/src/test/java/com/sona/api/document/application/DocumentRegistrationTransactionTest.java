package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.sona.api.document.application.DocumentRegistrationService.PdfUpload;
import com.sona.api.document.application.DocumentRegistrationService.RegisteredDocument;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.member.domain.MemberRepository;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.web.servlet.MultipartProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:h2:mem:sona-registration;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")
@ActiveProfiles("mock")
class DocumentRegistrationTransactionTest {

    @Autowired
    private MemberRepository members;

    @Autowired
    private ReviewRepository reviews;

    @Autowired
    private DocumentRepository documents;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MultipartProperties multipart;

    @Test
    void multipart_설정은_최대_파일_두_개와_요청_헤더를_수용한다() {
        assertThat(multipart.getMaxFileSize().toBytes()).isEqualTo(50L * 1024 * 1024);
        assertThat(multipart.getMaxRequestSize().toBytes()).isEqualTo(102L * 1024 * 1024);
        assertThat(multipart.getFileSizeThreshold().toBytes()).isZero();
    }

    @Test
    void 업로드_두_건_후_소유_검수와_두_문서를_커밋하고_다음_요청은_새_키를_쓴다() throws IOException {
        DocumentStorage storage = mock(DocumentStorage.class);
        var keys = ArgumentCaptor.forClass(String.class);
        var markers = ArgumentCaptor.forClass(String.class);
        long reviewCount = reviews.count();
        long documentCount = documents.count();
        doAnswer(invocation -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                            .isFalse();
                    return null;
                })
                .when(storage)
                .put(anyString(), anyLong(), anyString(), any());

        var service = service(storage, documents);
        var result = service.register(1L, upload("약관.pdf", 2), upload("상품설명서.pdf", 3));
        service.register(1L, upload("약관.pdf", 2), upload("상품설명서.pdf", 3));

        assertThat(reviews.count()).isEqualTo(reviewCount + 2);
        assertThat(documents.count()).isEqualTo(documentCount + 4);
        assertThat(jdbc.queryForObject("select member_id from reviews where id = ?", Long.class, result.reviewId()))
                .isEqualTo(1L);
        assertThat(result.title()).isEqualTo("상품설명서.pdf");
        assertThat(result.status()).isEqualTo(ReviewStatus.IN_PROGRESS);
        assertThat(result.currentStep()).isEqualTo(ReviewStep.DOC_UPLOAD);
        assertThat(result.documents()).extracting(RegisteredDocument::fileSize).containsExactly(2L, 3L);

        verify(storage, times(4)).put(keys.capture(), anyLong(), markers.capture(), any());
        assertThat(keys.getAllValues())
                .doesNotHaveDuplicates()
                .allMatch(key -> key.startsWith("test/review-documents/"));
        assertThat(markers.getAllValues()).doesNotHaveDuplicates().allMatch(marker -> !marker.isBlank());
        var saved = documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(result.reviewId());
        assertThat(saved)
                .extracting(Document::getDocumentType)
                .containsExactlyInAnyOrder(DocumentType.TERMS, DocumentType.PRODUCT_GUIDE);
        assertThat(saved).extracting(Document::getVersion).containsExactly(1L, 1L);
        assertThat(saved).extracting(Document::getOriginalFilename).containsExactlyInAnyOrder("약관.pdf", "상품설명서.pdf");
        assertThat(saved)
                .extracting(Document::getS3Path)
                .containsExactlyInAnyOrderElementsOf(keys.getAllValues().subList(0, 2));
        assertThat(saved)
                .extracting(Document::getId)
                .containsExactlyInAnyOrderElementsOf(result.documents().stream()
                        .map(RegisteredDocument::documentId)
                        .toList());
    }

    @Test
    void 두번째_문서_저장_실패는_이미_쓴_검수와_첫_문서도_롤백한다() throws IOException {
        var storage = mock(DocumentStorage.class);
        var failureRepository = mock(DocumentRepository.class);
        long reviewCount = reviews.count();
        long documentCount = documents.count();
        doAnswer(invocation -> {
                    Document document = invocation.getArgument(0);
                    if (document.getDocumentType() == DocumentType.PRODUCT_GUIDE) {
                        assertThat(reviews.count()).isEqualTo(reviewCount + 1);
                        assertThat(documents.count()).isEqualTo(documentCount + 1);
                        throw new DataIntegrityViolationException("second document write failed");
                    }
                    return documents.save(document);
                })
                .when(failureRepository)
                .save(any(Document.class));

        var service = service(storage, failureRepository);
        assertThatThrownBy(() -> service.register(1L, upload("약관.pdf", 2), upload("상품설명서.pdf", 3)))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR));

        assertThat(reviews.count()).isEqualTo(reviewCount);
        assertThat(documents.count()).isEqualTo(documentCount);
        var keys = ArgumentCaptor.forClass(String.class);
        verify(storage, times(2)).put(keys.capture(), anyLong(), anyString(), any());
        verify(storage).delete(keys.getAllValues().get(0));
        verify(storage).delete(keys.getAllValues().get(1));
    }

    private DocumentRegistrationService service(DocumentStorage storage, DocumentRepository repository) {
        return new DocumentRegistrationService(storage, members, reviews, repository, transactionManager, "test/");
    }

    private PdfUpload upload(String filename, int size) {
        return new PdfUpload(filename, size, () -> new ByteArrayInputStream(new byte[size]));
    }
}
