package com.sona.api.review.domain;

import com.sona.api.document.domain.DocumentType;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReviewRepository extends JpaRepository<Review, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Review r where r.id = :reviewId and r.member.id = :memberId")
    Optional<Review> lockOwnedForAnalysis(@Param("reviewId") Long reviewId, @Param("memberId") Long memberId);

    @Query("""
            select r.id as reviewId, guide.originalFilename as filename,
                   (select max(latest.version) from Document latest
                    where latest.review = r and latest.documentType = :documentType) as latestVersion,
                   (select max(e.roundNumber) from Experiment e
                    where e.review = r and e.status = com.sona.api.experiment.domain.ExperimentStatus.COMPLETED)
                       as latestRound,
                   r.status as status, r.currentStep as currentStep, r.updatedAt as updatedAt
            from Review r
            left join Document guide on guide.review = r and guide.documentType = :documentType
            where r.member.id = :memberId and r.status in :statuses
              and (guide.id is null or guide.version = (
                  select min(d.version) from Document d
                  where d.review = r and d.documentType = :documentType
              ))
            order by r.updatedAt desc, r.id desc
            """)
    List<ListItem> findListItems(
            @Param("memberId") Long memberId,
            @Param("statuses") Collection<ReviewStatus> statuses,
            @Param("documentType") DocumentType documentType,
            Limit limit);

    @Query(value = """
                    select analysis_phase from reviews
                    where id = :reviewId and current_step = 'ANALYZING' and analysis_attempt_id is not null
                      and analysis_lease_expires_at > CURRENT_TIMESTAMP
                    """, nativeQuery = true)
    Optional<String> findActiveAnalysisPhase(@Param("reviewId") Long reviewId);

    @Query(value = """
                    select exists (
                        select 1 from review_analysis_jobs
                        where review_id = :reviewId and state = 'FAILED'
                    )
                    """, nativeQuery = true)
    boolean hasFailedAnalysisJob(@Param("reviewId") Long reviewId);

    // Serialize deletion and experiment admission on the owned review.
    @Query(
            value = "select * from reviews where member_id = :memberId and id = :reviewId for update",
            nativeQuery = true)
    Optional<Review> lockOwned(@Param("memberId") Long memberId, @Param("reviewId") Long reviewId);

    // Revision admission locks the question before inserting a job with experiment and question FKs.
    @Query(value = "select id from questions where review_id = :reviewId order by id for update", nativeQuery = true)
    List<Long> lockQuestionsForDeletion(@Param("reviewId") Long reviewId);

    @Query(value = """
            select exists (
                select 1 from review_analysis_jobs
                where review_id = :reviewId and state in ('PENDING', 'QUEUED', 'RUNNING')
                union all
                select 1 from manual_question_jobs
                where review_id = :reviewId and state in ('PENDING', 'QUEUED', 'RUNNING')
                union all
                select 1 from revision_suggestion_jobs j
                join experiments e on e.id = j.experiment_id
                where e.review_id = :reviewId and j.state in ('PENDING', 'QUEUED', 'RUNNING')
            )
            """, nativeQuery = true)
    boolean hasActiveJobsForDeletion(@Param("reviewId") Long reviewId);

    @Query("""
            select distinct d.s3Path
            from Document d
            where d.review.id = :reviewId
              and not exists (
                  select 1 from Document sibling
                  where sibling.s3Path = d.s3Path and sibling.review.id <> :reviewId
              )
            """)
    List<String> findUnsharedDocumentKeys(@Param("reviewId") Long reviewId);

    interface ListItem {
        Long getReviewId();

        /** 처음 등록한 설명서(V1) 파일명. 수정본을 올려도 검수 이름은 바뀌지 않는다. */
        String getFilename();

        /** 가장 최근 설명서 버전 (V1만 있으면 1, 설명서가 없으면 null) */
        Long getLatestVersion();

        /** 끝난 실험 중 가장 최근 회차. 리포트의 V1·V2… 와 같은 번호다 (실험이 없으면 null) */
        Integer getLatestRound();

        ReviewStatus getStatus();

        ReviewStep getCurrentStep();

        LocalDateTime getUpdatedAt();
    }
}
