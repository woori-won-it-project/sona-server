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
            select r.id as reviewId, guide.originalFilename as filename, r.status as status,
                   r.currentStep as currentStep, r.updatedAt as updatedAt
            from Review r
            left join Document guide on guide.review = r and guide.documentType = :documentType
            where r.member.id = :memberId and r.status in :statuses
              and (guide.id is null or guide.version = (
                  select max(d.version) from Document d
                  where d.review = r and d.documentType = :documentType
              ))
            order by r.updatedAt desc, r.id desc
            """)
    List<ListItem> findListItems(
            @Param("memberId") Long memberId,
            @Param("statuses") Collection<ReviewStatus> statuses,
            @Param("documentType") DocumentType documentType,
            Limit limit);

    // PostgreSQL FOR UPDATE also conflicts with the FK lock acquired when inserting a new experiment.
    @Query(
            value = "select * from reviews where member_id = :memberId and id = :reviewId for update",
            nativeQuery = true)
    Optional<Review> findOwnedForDeletion(@Param("memberId") Long memberId, @Param("reviewId") Long reviewId);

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

        String getFilename();

        ReviewStatus getStatus();

        ReviewStep getCurrentStep();

        LocalDateTime getUpdatedAt();
    }
}
