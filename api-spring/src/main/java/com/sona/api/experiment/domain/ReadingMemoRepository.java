package com.sona.api.experiment.domain;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReadingMemoRepository extends JpaRepository<ReadingMemo, Long> {

    List<ReadingMemo> findByExperimentId(Long experimentId);

    Optional<ReadingMemo> findByExperimentIdAndReviewPersonaId(Long experimentId, Long reviewPersonaId);

    boolean existsByExperimentIdAndFirstImpression(Long experimentId, String firstImpression);

    void deleteByExperimentId(Long experimentId);
}
