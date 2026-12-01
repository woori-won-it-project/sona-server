package com.sona.api.question.domain;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface QuestionRepository extends JpaRepository<Question, Long> {

    List<Question> findByReviewIdOrderByIdAsc(Long reviewId);

    List<Question> findByReviewIdAndStatusOrderByIdAsc(Long reviewId, QuestionStatus status);

    @Query("""
            select q.review.id from Question q
            where q.id = :questionId and q.review.member.id = :memberId
            """)
    Optional<Long> findOwnedReviewId(@Param("memberId") Long memberId, @Param("questionId") Long questionId);
}
