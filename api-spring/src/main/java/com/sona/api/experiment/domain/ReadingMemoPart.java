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
import java.util.List;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 메모 한 구간: 페르소나가 그 구간에서 읽은 글과 AI 가 쓴 메모 줄 (자르기 전).
 * 재실험에서 같은 사람이 같은 글을 같은 한도로 읽은 구간은 이 메모를 그대로 다시 쓴다.
 */
@Getter
@Entity
@Table(
        name = "reading_memo_parts",
        uniqueConstraints = @UniqueConstraint(columnNames = {"experiment_id", "review_persona_id", "part_index"}))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ReadingMemoPart extends BaseCreatedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "experiment_id", nullable = false)
    private Experiment experiment;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "review_persona_id", nullable = false)
    private ReviewPersona reviewPersona;

    @Column(name = "part_index", nullable = false)
    private Integer partIndex;

    @Column(name = "seen_text", nullable = false, columnDefinition = "TEXT")
    private String seenText;

    @Column(name = "memo_budget", nullable = false)
    private Integer memoBudget;

    /** 메모 줄, 줄바꿈으로 구분 (줄 안의 줄바꿈은 공백으로 바꿔 저장) */
    @Column(name = "memo_lines", nullable = false, columnDefinition = "TEXT")
    private String memoLines;

    @Column(name = "first_impression", columnDefinition = "TEXT")
    private String firstImpression;

    @Builder
    private ReadingMemoPart(
            Experiment experiment,
            ReviewPersona reviewPersona,
            Integer partIndex,
            String seenText,
            Integer memoBudget,
            List<String> lines,
            String firstImpression) {
        this.experiment = experiment;
        this.reviewPersona = reviewPersona;
        this.partIndex = partIndex;
        this.seenText = seenText;
        this.memoBudget = memoBudget;
        this.memoLines =
                String.join("\n", lines.stream().map(l -> l.replace('\n', ' ')).toList());
        this.firstImpression = firstImpression;
    }

    public List<String> lines() {
        return memoLines.isEmpty() ? List.of() : List.of(memoLines.split("\n"));
    }
}
