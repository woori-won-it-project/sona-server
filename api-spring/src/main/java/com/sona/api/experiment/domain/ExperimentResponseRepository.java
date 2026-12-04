package com.sona.api.experiment.domain;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ExperimentResponseRepository extends JpaRepository<ExperimentResponse, Long> {

    List<ExperimentResponse> findByExperimentId(Long experimentId);

    List<ExperimentResponse> findByExperimentIdIn(List<Long> experimentIds);

    List<ExperimentResponse> findByExperimentIdAndReviewPersonaId(Long experimentId, Long reviewPersonaId);

    void deleteByExperimentId(Long experimentId);

    long countByExperimentId(Long experimentId);

    /** 답이 저장된(풀이를 마친) 페르소나 ID. 한 사람의 답은 한꺼번에 저장된다 (이슈 #151) */
    @Query("""
            select distinct r.reviewPersona.persona.id from ExperimentResponse r
            where r.experiment.id = :experimentId
            order by r.reviewPersona.persona.id
            """)
    List<Long> findCompletedPersonaIds(@Param("experimentId") Long experimentId);
}
