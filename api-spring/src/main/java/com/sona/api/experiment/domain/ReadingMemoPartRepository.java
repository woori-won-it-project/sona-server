package com.sona.api.experiment.domain;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReadingMemoPartRepository extends JpaRepository<ReadingMemoPart, Long> {

    List<ReadingMemoPart> findByExperimentIdAndReviewPersonaId(Long experimentId, Long reviewPersonaId);

    void deleteByExperimentId(Long experimentId);
}
