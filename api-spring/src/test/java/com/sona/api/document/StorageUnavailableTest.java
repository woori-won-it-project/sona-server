package com.sona.api.document;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentProductCheck;
import com.sona.api.document.application.DocumentRegistrationService.PdfUpload;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.RevisedDocumentService;
import com.sona.api.document.domain.ClauseRepository;
import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentRepository;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.api.StartExperimentRequest;
import com.sona.api.experiment.application.ExperimentService;
import com.sona.api.experiment.application.GuideTextPreparer;
import com.sona.api.experiment.domain.ExperimentDocumentRepository;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.ExperimentType;
import com.sona.api.experiment.domain.ReadingMemoRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.persona.domain.ReviewPersona;
import com.sona.api.persona.domain.ReviewPersonaRepository;
import com.sona.api.question.application.QuestionApprovalChecker;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.review.application.ReviewDeletionService;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.review.domain.Review;
import com.sona.api.review.domain.ReviewRepository;
import com.sona.api.review.domain.ReviewStatus;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;

/** 문서 저장소(S3) 설정이 없을 때 저장소가 필요한 요청은 원인 없는 500 이 아니라 STORAGE_UNAVAILABLE 로 거절한다 (이슈 #82) */
class StorageUnavailableTest {

    @SuppressWarnings("unchecked")
    private final ObjectProvider<DocumentStorage> noStorage = mock(ObjectProvider.class);

    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    @Test
    void 수정본_등록은_저장소가_없으면_STORAGE_UNAVAILABLE() {
        var service = new RevisedDocumentService(
                noStorage,
                mock(ReviewFinder.class),
                mock(DocumentRepository.class),
                mock(ExperimentRepository.class),
                mock(DocumentProductCheck.class),
                transactions,
                "");
        var pdf = new PdfUpload("guide.pdf", 1, () -> new ByteArrayInputStream(new byte[] {1}));

        assertStorageUnavailable(() -> service.register(1L, 1L, pdf, new byte[] {1}));
    }

    @Test
    void 지울_파일이_있는_검수_삭제는_저장소가_없으면_STORAGE_UNAVAILABLE() {
        var reviews = mock(ReviewRepository.class);
        var review = mock(Review.class);
        when(review.getStatus()).thenReturn(ReviewStatus.IN_PROGRESS);
        when(reviews.lockOwned(1L, 1L)).thenReturn(Optional.of(review));
        when(reviews.findUnsharedDocumentKeys(1L)).thenReturn(List.of("review-documents/a/terms.pdf"));
        var experiments = mock(ExperimentRepository.class);
        when(experiments.existsByReviewIdAndStatus(1L, ExperimentStatus.RUNNING))
                .thenReturn(false);
        var service = new ReviewDeletionService(reviews, experiments, noStorage);

        assertStorageUnavailable(() -> service.deleteOwned(1L, 1L));
    }

    @Test
    void 저장소가_없으면_설명서_글_준비는_건너뛰고_거절은_실험_시작_검사에_맡긴다() {
        var clauses = mock(ClauseRepository.class);
        when(clauses.findByDocumentIdOrderBySequenceAsc(anyLong())).thenReturn(List.of());

        assertThatCode(() -> preparer(clauses).prepare(1L, 1L)).doesNotThrowAnyException();
    }

    @Test
    void 설명서_글이_없고_저장소도_없으면_실험_시작은_다른_검사를_통과한_뒤_STORAGE_UNAVAILABLE() {
        var guide = mock(Document.class);
        when(guide.getId()).thenReturn(10L);
        var documents = mock(DocumentRepository.class);
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(1L, DocumentType.PRODUCT_GUIDE))
                .thenReturn(Optional.of(guide));
        var approvals = mock(QuestionApprovalChecker.class);
        when(approvals.requireApproved(1L)).thenReturn(List.of(mock(Question.class)));
        var personas = mock(ReviewPersonaRepository.class);
        when(personas.findByReviewId(1L)).thenReturn(List.of(mock(ReviewPersona.class)));
        var clauses = mock(ClauseRepository.class);
        when(clauses.findByDocumentIdOrderBySequenceAsc(10L)).thenReturn(List.of());
        var service = new ExperimentService(
                mock(ExperimentRepository.class),
                mock(ExperimentDocumentRepository.class),
                mock(ExperimentResponseRepository.class),
                mock(ReadingMemoRepository.class),
                personas,
                documents,
                mock(QuestionOptionRepository.class),
                mock(com.sona.api.question.domain.QuestionRepository.class),
                approvals,
                mock(ReviewFinder.class),
                mock(ApplicationEventPublisher.class),
                clauses,
                noStorage);

        assertStorageUnavailable(() -> service.start(1L, 1L, new StartExperimentRequest(ExperimentType.INITIAL, null)));
    }

    private GuideTextPreparer preparer(ClauseRepository clauses) {
        var guide = mock(Document.class);
        when(guide.getId()).thenReturn(10L);
        when(guide.getS3Path()).thenReturn("review-documents/a/guide.pdf");
        var documents = mock(DocumentRepository.class);
        when(documents.findTopByReviewIdAndDocumentTypeOrderByVersionDesc(1L, DocumentType.PRODUCT_GUIDE))
                .thenReturn(Optional.of(guide));
        when(documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(1L)).thenReturn(List.of(guide));
        var evidences = mock(QuestionEvidenceRepository.class);
        when(evidences.findByQuestionIdIn(any())).thenReturn(List.of());
        return new GuideTextPreparer(
                mock(ReviewFinder.class),
                documents,
                clauses,
                mock(QuestionApprovalChecker.class),
                evidences,
                mock(com.sona.api.experiment.domain.ExperimentDocumentRepository.class),
                noStorage,
                transactions,
                15000);
    }

    private static void assertStorageUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode())
                                .isEqualTo(ErrorCode.STORAGE_UNAVAILABLE));
    }
}
