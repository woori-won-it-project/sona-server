package com.sona.api.experiment.domain;

import com.sona.api.global.entity.BaseCreatedEntity;
import com.sona.api.persona.domain.ReviewPersona;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 읽기 메모 (spec 4.7.2): 페르소나가 설명서를 읽고 남긴 메모. 답할 때는 설명서 없이 이 메모만 본다. */
@Getter
@Entity
@Table(
        name = "reading_memos",
        uniqueConstraints = @UniqueConstraint(columnNames = {"experiment_id", "review_persona_id"}))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ReadingMemo extends BaseCreatedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "experiment_id", nullable = false)
    private Experiment experiment;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "review_persona_id", nullable = false)
    private ReviewPersona reviewPersona;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String memo;

    @Column(name = "first_impression", columnDefinition = "TEXT")
    private String firstImpression;

    // 아래는 읽기 결과 (이슈 #50). 이 칸이 생기기 전에 끝난 실험은 null

    /** 실제로 읽은 문장 수 */
    @Column(name = "read_count")
    private Integer readCount;

    /** 설명서 전체 문장 수 */
    @Column(name = "total_sentences")
    private Integer totalSentences;

    /** 메모 글자 수 한도 (기억할 수 있는 양) */
    @Column(name = "memo_budget")
    private Integer memoBudget;

    /** 통째로 놓친 내용의 질문 id, 쉼표로 구분 */
    @Column(name = "missed_question_ids", columnDefinition = "TEXT")
    private String missedQuestionIds;

    /** 어려워서 □□ 로 가려진 용어, 줄바꿈으로 구분 */
    @Column(name = "masked_terms", columnDefinition = "TEXT")
    private String maskedTerms;

    @Builder
    private ReadingMemo(
            Experiment experiment,
            ReviewPersona reviewPersona,
            String memo,
            String firstImpression,
            Integer readCount,
            Integer totalSentences,
            Integer memoBudget,
            String missedQuestionIds,
            String maskedTerms) {
        this.experiment = experiment;
        this.reviewPersona = reviewPersona;
        this.memo = memo;
        this.firstImpression = firstImpression;
        this.readCount = readCount;
        this.totalSentences = totalSentences;
        this.memoBudget = memoBudget;
        this.missedQuestionIds = missedQuestionIds;
        this.maskedTerms = maskedTerms;
    }
}
