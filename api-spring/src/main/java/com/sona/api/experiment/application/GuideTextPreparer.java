package com.sona.api.experiment.application;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentUploadValidator;
import com.sona.api.document.application.GuidePageSelector;
import com.sona.api.document.application.GuidePdfText;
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
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 실험 직전에, 최신 상품설명서에 페르소나가 읽을 글(조항)이 없으면 PDF 에서 만들어 저장한다 (이슈 #90).
 *
 * <ul>
 *   <li>첫 버전: 승인 문항의 상품설명서 근거 쪽 + 가까운 쪽을 분량 한도까지 ({@link GuidePageSelector})
 *   <li>수정본: 이전 버전이 읽은 글이 옮겨 간 자리 ({@link RevisedPageFollower}, 이슈 #213). 고치면서 글이 다음 쪽으로
 *       밀려도 같은 글을 읽어야 전후 비교가 공정하다. 옮겨 간 자리를 못 찾으면 이전 버전과 같은 쪽 번호
 * </ul>
 *
 * 문서 저장소가 없는 환경(mock·test, S3 없는 로컬)에서는 아무것도 하지 않는다. 조항은 시드 데이터나 스크립트가 넣는다.
 * PDF 를 받는 동안 DB 트랜잭션을 열지 않는다.
 */
@Slf4j
@Component
public class GuideTextPreparer {

    static final String GUIDE_EVIDENCE_PREFIX = "[상품설명서 근거]";

    private final ReviewFinder reviewFinder;
    private final DocumentRepository documents;
    private final ClauseRepository clauses;
    private final QuestionApprovalChecker approvals;
    private final QuestionEvidenceRepository evidences;
    private final ExperimentDocumentRepository experimentDocuments;
    private final ObjectProvider<DocumentStorage> storages;
    private final TransactionTemplate transaction;
    private final int budget;

    public GuideTextPreparer(
            ReviewFinder reviewFinder,
            DocumentRepository documents,
            ClauseRepository clauses,
            QuestionApprovalChecker approvals,
            QuestionEvidenceRepository evidences,
            ExperimentDocumentRepository experimentDocuments,
            ObjectProvider<DocumentStorage> storages,
            PlatformTransactionManager transactionManager,
            @Value("${sona.experiment.guide-chars:15000}") int budget) {
        this.reviewFinder = reviewFinder;
        this.documents = documents;
        this.clauses = clauses;
        this.approvals = approvals;
        this.evidences = evidences;
        this.experimentDocuments = experimentDocuments;
        this.storages = storages;
        this.transaction = new TransactionTemplate(transactionManager);
        this.budget = budget;
    }

    public void prepare(Long memberId, Long reviewId) {
        prepare(memberId, reviewId, null);
    }

    /** @param parentExperimentId 재실험 기준 실험. 있으면 그 실험의 설명서가 읽은 글을 따라 읽는다 (이슈 #213) */
    public void prepare(Long memberId, Long reviewId, Long parentExperimentId) {
        DocumentStorage storage = storages.getIfAvailable();
        if (storage == null) {
            // 저장소가 없으면 글을 만들 수 없다. 실험 시작 검사를 모두 통과한 뒤 ExperimentService 가 거절한다 (이슈 #82)
            return;
        }
        Plan plan = transaction.execute(status -> plan(memberId, reviewId, parentExperimentId));
        if (plan == null) {
            return;
        }
        List<String> pages = GuidePdfText.pages(read(storage, plan.s3Path()));
        List<RevisedPageFollower.Part> parts = plan.previousPages() == null
                ? wholePages(pages, GuidePageSelector.select(pages, plan.evidencePages(), budget))
                : RevisedPageFollower.follow(plan.previousTexts(), pages);
        if (parts.isEmpty() && plan.previousPages() != null) {
            parts = wholePages(
                    pages,
                    plan.previousPages().stream()
                            .filter(p -> p <= pages.size() && !pages.get(p - 1).isBlank())
                            .toList());
        }
        if (parts.isEmpty()) {
            throw GuidePdfText.textPdfRequired();
        }
        List<RevisedPageFollower.Part> chosen = parts;
        transaction.executeWithoutResult(status -> {
            reviewFinder.lockOwned(memberId, reviewId);
            save(plan.guideId(), chosen);
        });
        log.info(
                "설명서 글 저장 review={} guide={} pages={} chars={}",
                reviewId,
                plan.guideId(),
                chosen.stream().map(RevisedPageFollower.Part::page).toList(),
                chosen.stream().mapToInt(part -> part.content().length()).sum());
    }

    private Plan plan(Long memberId, Long reviewId, Long parentExperimentId) {
        reviewFinder.getOwned(memberId, reviewId);
        Document guide = documents
                .findTopByReviewIdAndDocumentTypeOrderByVersionDesc(reviewId, DocumentType.PRODUCT_GUIDE)
                .orElse(null);
        if (guide == null
                || !clauses.findByDocumentIdOrderBySequenceAsc(guide.getId()).isEmpty()) {
            return null;
        }
        // 승인이 끝나야 근거 쪽이 정해진다. 덜 끝났으면 여기서 실험 시작과 같은 오류를 낸다
        List<Question> approved = approvals.requireApproved(reviewId);
        // 기준 실험이 있으면 그 실험의 설명서, 없으면 바로 앞 버전 설명서가 읽은 글을 따라 읽는다.
        // V2 결과가 잘못 나와 V1 에서 다시 재실험하면 V1 이 읽은 글을 따라가야 한다 (이슈 #213)
        Long parentGuideId = parentExperimentId == null
                ? null
                : experimentDocuments.findByExperimentId(parentExperimentId).stream()
                        .map(ExperimentDocument::getDocument)
                        .filter(d -> d.getDocumentType() == DocumentType.PRODUCT_GUIDE)
                        .map(Document::getId)
                        .findFirst()
                        .orElse(null);
        List<Clause> previous = documents.findByReviewIdOrderByDocumentTypeAscVersionAsc(reviewId).stream()
                .filter(d -> d.getDocumentType() == DocumentType.PRODUCT_GUIDE && d.getVersion() < guide.getVersion())
                .filter(d -> parentGuideId == null || d.getId().equals(parentGuideId))
                .sorted(Comparator.comparing(Document::getVersion).reversed())
                .map(d -> clauses.findByDocumentIdOrderBySequenceAsc(d.getId()))
                .filter(list -> !list.isEmpty())
                .findFirst()
                .orElse(null);
        List<Integer> previousPages = previous == null
                ? null
                : List.copyOf(new TreeSet<>(
                        previous.stream().map(Clause::getStartPage).toList()));
        List<RevisedPageFollower.Part> previousTexts = previous == null
                ? List.of()
                : previous.stream()
                        .map(c -> new RevisedPageFollower.Part(c.getStartPage(), c.getContent()))
                        .toList();
        List<Integer> evidencePages =
                evidences
                        .findByQuestionIdIn(
                                approved.stream().map(Question::getId).toList())
                        .stream()
                        .filter(e ->
                                e.getSourcePage() != null && e.getEvidenceText().startsWith(GUIDE_EVIDENCE_PREFIX))
                        .map(QuestionEvidence::getSourcePage)
                        .distinct()
                        .toList();
        return new Plan(guide.getId(), guide.getS3Path(), previousPages, previousTexts, evidencePages);
    }

    private static List<RevisedPageFollower.Part> wholePages(List<String> pages, List<Integer> chosen) {
        return chosen.stream()
                .map(page -> new RevisedPageFollower.Part(page, pages.get(page - 1)))
                .toList();
    }

    private void save(Long guideId, List<RevisedPageFollower.Part> chosen) {
        // 동시에 두 번 시작해도 한 번만 넣는다
        if (!clauses.findByDocumentIdOrderBySequenceAsc(guideId).isEmpty()) {
            return;
        }
        Document guide = documents.getReferenceById(guideId);
        int sequence = 1;
        for (var part : chosen) {
            clauses.save(Clause.builder()
                    .document(guide)
                    .clauseNumber("p" + part.page())
                    .content(part.content())
                    .startPage(part.page())
                    .endPage(part.page())
                    .sequence(sequence++)
                    .build());
        }
    }

    private static byte[] read(DocumentStorage storage, String key) {
        try (var input = storage.get(key).orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR))) {
            byte[] bytes = input.readNBytes(DocumentUploadValidator.MAX_FILE_SIZE + 1);
            if (bytes.length > DocumentUploadValidator.MAX_FILE_SIZE) {
                throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
            }
            return bytes;
        } catch (IOException failure) {
            var exception = new BusinessException(ErrorCode.INTERNAL_ERROR);
            exception.initCause(failure);
            throw exception;
        }
    }

    private record Plan(
            Long guideId,
            String s3Path,
            List<Integer> previousPages,
            List<RevisedPageFollower.Part> previousTexts,
            List<Integer> evidencePages) {}
}
