package com.sona.api.experiment.application;

import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentDocument;
import com.sona.api.experiment.domain.ExperimentDocumentRepository;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.ExperimentType;
import java.util.EnumSet;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 검수에서 아직 끝나지 않은 실험 (검수 상세의 activeExperiment, 이슈 #160). 화면이 진행 중 실험으로 이어 들어갈 때 쓴다.
 * 끝난 상태(COMPLETED, FAILED)만 빼므로, 대기 같은 상태가 새로 생겨도 진행 중으로 본다. 소유자 확인은 부르는 쪽이 한다.
 */
@Component
@RequiredArgsConstructor
public class ActiveExperimentQuery {
    private static final EnumSet<ExperimentStatus> FINISHED =
            EnumSet.of(ExperimentStatus.COMPLETED, ExperimentStatus.FAILED);

    private final ExperimentRepository experiments;
    private final ExperimentDocumentRepository experimentDocuments;

    @Transactional(readOnly = true)
    public Optional<ActiveExperiment> find(long reviewId) {
        return experiments
                .findTopByReviewIdAndStatusNotInOrderByIdDesc(reviewId, FINISHED)
                .map(this::toActive);
    }

    private ActiveExperiment toActive(Experiment experiment) {
        Optional<Document> guide = experimentDocuments.findByExperimentId(experiment.getId()).stream()
                .map(ExperimentDocument::getDocument)
                .filter(document -> document.getDocumentType() == DocumentType.PRODUCT_GUIDE)
                .findFirst();
        Experiment parent = experiment.getParentExperiment();
        return new ActiveExperiment(
                experiment.getId(),
                experiment.isInitial() ? ExperimentType.INITIAL : ExperimentType.RERUN,
                parent == null ? null : parent.getId(),
                experiment.getRoundNumber(),
                experiment.getStatus(),
                guide.map(Document::getId).orElse(null),
                guide.map(Document::getVersion).orElse(null));
    }

    /** documentId·documentVersion 은 이 실험에서 페르소나가 읽는 상품설명서 */
    public record ActiveExperiment(
            Long experimentId,
            ExperimentType experimentType,
            Long parentExperimentId,
            Integer roundNumber,
            ExperimentStatus status,
            Long documentId,
            Long documentVersion) {}
}
