package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentProductCheck.Mode;
import com.sona.api.document.application.DocumentRegistrationService.PdfUpload;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.review.application.ReviewFinder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

/** 이슈 #126: 10 수정본은 저장소에 있는 기존 약관과 상품명을 비교하고, 다르면 올리기 전에 막는다 */
class RevisedDocumentProductCheckTest {

    static final String TERMS_KEY = "review-documents/a/terms.pdf";
    static final byte[] TERMS = "TERMS".getBytes(StandardCharsets.UTF_8);

    private final DocumentStorage storage = mock(DocumentStorage.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private byte[] guide;

    @BeforeEach
    void setUp() throws Exception {
        guide = textPdf();
        when(experiments.existsByReviewIdAndStatus(3L, ExperimentStatus.RUNNING))
                .thenReturn(false);
        when(experiments.existsByReviewIdAndStatus(3L, ExperimentStatus.COMPLETED))
                .thenReturn(true);
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(3L, DocumentType.PRODUCT_GUIDE))
                .thenReturn(Optional.of(document(DocumentType.PRODUCT_GUIDE, "review-documents/a/product-guide.pdf")));
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(3L, DocumentType.TERMS))
                .thenReturn(Optional.of(document(DocumentType.TERMS, TERMS_KEY)));
        when(storage.get(TERMS_KEY)).thenAnswer(invocation -> Optional.of(new ByteArrayInputStream(TERMS)));
    }

    @Test
    void 기존_약관과_다른_상품이면_올리기_전에_거절한다() throws Exception {
        var service = service("무배당우리WON하는암보험");

        assertThatThrownBy(() -> service.register(7L, 3L, upload(), guide))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.DOCUMENT_PRODUCT_MISMATCH));
        verify(storage).get(TERMS_KEY);
        verify(storage, never()).put(anyString(), anyLong(), anyString(), any());
    }

    @Test
    void 기존_약관과_같은_상품이면_올린다() throws Exception {
        var service = service("무배당 엔젤 New 독특한 암치료보험 상품설명서");

        // 저장 단계는 이 테스트 대상이 아니라 실패해도 된다. 업로드까지 갔는지만 본다
        try {
            service.register(7L, 3L, upload(), guide);
        } catch (RuntimeException ignored) {
            // 가짜 리포지토리라 저장 결과가 없다
        }
        verify(storage).put(anyString(), eq((long) guide.length), anyString(), any());
    }

    private RevisedDocumentService service(String guideName) {
        // 저장소 약관 내용("TERMS")이면 약관 상품명, 그 밖(수정본 PDF)이면 guideName
        DocumentProductCheck.NameReader reader = source -> {
            try (InputStream input = source.open()) {
                return Optional.of(
                        new String(input.readAllBytes(), StandardCharsets.UTF_8).equals("TERMS")
                                ? "무배당엔젤 New독특한암치료보험(갱신형)"
                                : guideName);
            }
        };
        @SuppressWarnings("unchecked")
        ObjectProvider<DocumentStorage> storages = mock(ObjectProvider.class);
        when(storages.getIfAvailable()).thenReturn(storage);
        return new RevisedDocumentService(
                storages,
                mock(ReviewFinder.class),
                documents,
                experiments,
                new DocumentProductCheck(Mode.BLOCK, reader),
                mock(PlatformTransactionManager.class),
                "");
    }

    private PdfUpload upload() {
        return new PdfUpload("guide-v2.pdf", guide.length, () -> new ByteArrayInputStream(guide));
    }

    private static Document document(DocumentType type, String key) {
        return Document.builder()
                .documentType(type)
                .version(1L)
                .originalFilename(key)
                .s3Path(key)
                .build();
    }

    private static byte[] textPdf() throws IOException {
        try (var document = new PDDocument();
                var output = new ByteArrayOutputStream()) {
            var page = new PDPage();
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 700);
                content.showText("revised guide");
                content.endText();
            }
            document.save(output);
            return output.toByteArray();
        }
    }
}
