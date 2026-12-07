package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sona.api.document.domain.Document;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentDocument;
import com.sona.api.experiment.domain.ExperimentDocumentRepository;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.ExperimentType;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ActiveExperimentQueryUnitTest {
    private final ExperimentRepository experiments = mock(ExperimentRepository.class);
    private final ExperimentDocumentRepository documents = mock(ExperimentDocumentRepository.class);
    private final ActiveExperimentQuery query = new ActiveExperimentQuery(experiments, documents);

    @Test
    void restoresRerunWithItsGuideAndParent() {
        var rerun = mock(Experiment.class);
        var parent = mock(Experiment.class);
        when(rerun.getId()).thenReturn(20L);
        when(rerun.getParentExperiment()).thenReturn(parent);
        when(parent.getId()).thenReturn(19L);
        when(rerun.getRoundNumber()).thenReturn(2);
        when(rerun.getStatus()).thenReturn(ExperimentStatus.RUNNING);
        givenActive(Optional.of(rerun));
        var guide = mock(Document.class);
        when(guide.getDocumentType()).thenReturn(DocumentType.PRODUCT_GUIDE);
        when(guide.getId()).thenReturn(51L);
        when(guide.getVersion()).thenReturn(2L);
        var terms = mock(Document.class);
        when(terms.getDocumentType()).thenReturn(DocumentType.TERMS);
        var linkedDocuments = List.of(link(terms), link(guide));
        when(documents.findByExperimentId(20L)).thenReturn(linkedDocuments);

        assertThat(query.find(9L))
                .contains(new ActiveExperimentQuery.ActiveExperiment(
                        20L, ExperimentType.RERUN, 19L, 2, ExperimentStatus.RUNNING, 51L, 2L));
    }

    @Test
    void skipsDocumentLookupWhenOnlyFinishedExperimentsExist() {
        givenActive(Optional.empty());

        assertThat(query.find(9L)).isEmpty();
        verifyNoInteractions(documents);
    }

    private void givenActive(Optional<Experiment> experiment) {
        when(experiments.findTopByReviewIdAndStatusNotInOrderByIdDesc(
                        9L, EnumSet.of(ExperimentStatus.COMPLETED, ExperimentStatus.FAILED)))
                .thenReturn(experiment);
    }

    private ExperimentDocument link(Document document) {
        var link = mock(ExperimentDocument.class);
        when(link.getDocument()).thenReturn(document);
        return link;
    }
}
