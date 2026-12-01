package com.sona.api.revision.domain;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RevisionSuggestionRepository extends JpaRepository<RevisionSuggestion, Long> {

    List<RevisionSuggestion> findByExperimentId(Long experimentId);

    boolean existsByExperimentIdAndQuestionId(Long experimentId, Long questionId);

    Optional<RevisionSuggestion> findByExperimentIdAndQuestionId(Long experimentId, Long questionId);
}
