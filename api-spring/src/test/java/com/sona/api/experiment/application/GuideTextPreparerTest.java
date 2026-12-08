package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.Clause;
import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.domain.ExperimentDocument;
import com.sona.api.experiment.domain.ExperimentDocumentRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.application.QuestionApprovalChecker;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionEvidence;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.review.application.ReviewFinder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

class GuideTextPreparerTest {
    private final ReviewFinder reviews = mock(ReviewFinder.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final ClauseRepository clauses = mock(ClauseRepository.class);
    private final QuestionApprovalChecker approvals = mock(QuestionApprovalChecker.class);
    private final QuestionEvidenceRepository evidences = mock(QuestionEvidenceRepository.class);
    private final ExperimentDocumentRepository experimentDocuments = mock(ExperimentDocumentRepository.class);
    private final DocumentStorage storage = mock(DocumentStorage.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<DocumentStorage> storages = mock(ObjectProvider.class);

    private final GuideTextPreparer preparer = new GuideTextPreparer(
            reviews,
            documents,
            clauses,
            approvals,
            evidences,
            experimentDocuments,
            storages,
            mock(PlatformTransactionManager.class),
            1000);

    @Test
    void rerunUsesSamePageAsPreviousGuide() throws IOException {
        var previous = guide(4L, 1L);
        var guide = guide(5L, 2L);
        when(documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(3L)).thenReturn(List.of(guide, previous));
        when(clauses.findByDocumentIdOrderBySequenceAsc(4L))
                .thenReturn(
                        List.of(Clause.builder().document(previous).startPage(2).build()));
        when(storage.get("guide.pdf")).thenReturn(Optional.of(pdf("Introduction", "Coverage begins after 90 days.")));
        when(documents.getReferenceById(5L)).thenReturn(guide);

        preparer.prepare(7L, 3L);

        var clause = ArgumentCaptor.forClass(Clause.class);
        verify(clauses).save(clause.capture());
        assertThat(clause.getValue().getContent()).contains("Coverage begins after 90 days.");
        assertThat(clause.getValue().getDocument()).isSameAs(guide);
        assertThat(clause.getValue().getStartPage()).isEqualTo(2);
        assertThat(clause.getValue().getSequence()).isEqualTo(1);
        verify(reviews).lockOwned(7L, 3L);
    }

    /** V2 결과가 잘못 나와 V1 을 기준으로 다시 재실험하면 V2 가 아니라 V1 이 읽은 글을 따라 읽는다 (이슈 #213) */
    @Test
    void rerunFromOlderExperimentFollowsThatExperimentsGuide() throws IOException {
        var v1 = guide(4L, 1L);
        var v2 = guide(5L, 2L);
        var v3 = guide(6L, 3L);
        when(documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(3L)).thenReturn(List.of(v1, v2, v3));
        when(clauses.findByDocumentIdOrderBySequenceAsc(4L))
                .thenReturn(List.of(Clause.builder()
                        .document(v1)
                        .startPage(1)
                        .content("Introduction")
                        .build()));
        when(clauses.findByDocumentIdOrderBySequenceAsc(5L))
                .thenReturn(List.of(Clause.builder()
                        .document(v2)
                        .startPage(2)
                        .content("Coverage begins after 90 days.")
                        .build()));
        var link = mock(ExperimentDocument.class);
        when(link.getDocument()).thenReturn(v1);
        when(experimentDocuments.findByExperimentId(92L)).thenReturn(List.of(link));
        when(storage.get("guide.pdf")).thenReturn(Optional.of(pdf("Introduction", "Coverage begins after 90 days.")));
        when(documents.getReferenceById(6L)).thenReturn(v3);

        preparer.prepare(7L, 3L, 92L);

        var clause = ArgumentCaptor.forClass(Clause.class);
        verify(clauses).save(clause.capture());
        assertThat(clause.getValue().getStartPage()).isEqualTo(1);
        assertThat(clause.getValue().getContent()).contains("Introduction");
    }

    @Test
    void initialGuideSavesEvidencePage() throws IOException {
        var guide = guide(5L, 1L);
        when(documents.getReferenceById(5L)).thenReturn(guide);
        var question = mock(Question.class);
        when(question.getId()).thenReturn(30L);
        when(approvals.requireApproved(3L)).thenReturn(List.of(question));
        var quote = QuestionEvidence.builder()
                .sourcePage(1)
                .evidenceText(GuideTextPreparer.GUIDE_EVIDENCE_PREFIX + "\nCoverage begins after 90 days.")
                .build();
        when(evidences.findByQuestionIdIn(List.of(30L))).thenReturn(List.of(quote));
        when(storage.get("guide.pdf")).thenReturn(Optional.of(pdf("Coverage begins after 90 days.")));

        preparer.prepare(7L, 3L);

        var clause = ArgumentCaptor.forClass(Clause.class);
        verify(clauses).save(clause.capture());
        assertThat(clause.getValue().getStartPage()).isEqualTo(1);
        assertThat(clause.getValue().getContent()).contains("Coverage begins after 90 days.");
    }

    @Test
    void missingStoredPdfFailsBeforeLockingReviewForWrite() {
        guide(5L, 1L);
        assertThatThrownBy(() -> preparer.prepare(7L, 3L))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR));
        verify(reviews, never()).lockOwned(7L, 3L);
    }

    @Test
    void existingGuideTextSkipsExtraction() {
        var guide = guide(5L, 1L);
        when(clauses.findByDocumentIdOrderBySequenceAsc(5L))
                .thenReturn(
                        List.of(Clause.builder().document(guide).startPage(1).build()));
        preparer.prepare(7L, 3L);
        verifyNoInteractions(storage, approvals, evidences);
    }

    private Document guide(Long id, Long version) {
        when(storages.getIfAvailable()).thenReturn(storage);
        var guide = mock(Document.class);
        when(guide.getId()).thenReturn(id);
        when(guide.getVersion()).thenReturn(version);
        when(guide.getDocumentType()).thenReturn(DocumentType.PRODUCT_GUIDE);
        when(guide.getS3Path()).thenReturn("guide.pdf");
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(3L, DocumentType.PRODUCT_GUIDE))
                .thenReturn(Optional.of(guide));
        return guide;
    }

    private ByteArrayInputStream pdf(String... pages) throws IOException {
        var output = new ByteArrayOutputStream();
        try (var pdf = new PDDocument()) {
            for (String text : pages) {
                var page = new PDPage();
                pdf.addPage(page);
                try (var content = new PDPageContentStream(pdf, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(36, 700);
                    content.showText(text);
                    content.endText();
                }
            }
            pdf.save(output);
        }
        return new ByteArrayInputStream(output.toByteArray());
    }
}
