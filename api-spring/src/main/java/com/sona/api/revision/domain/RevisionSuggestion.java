package com.sona.api.revision.domain;

import com.sona.api.document.domain.Document;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.global.entity.BaseCreatedEntity;
import com.sona.api.question.domain.Question;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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

/** AI 가 만든 상품설명서 수정 제안. 실험 하나, 질문 하나에 한 개. */
@Getter
@Entity
@Table(
        name = "revision_suggestions",
        uniqueConstraints = @UniqueConstraint(columnNames = {"experiment_id", "question_id"}))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RevisionSuggestion extends BaseCreatedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 고칠 문장이 있는 문서 (상품설명서) */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "document_id", nullable = false)
    private Document document;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "question_id", nullable = false)
    private Question question;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "experiment_id", nullable = false)
    private Experiment experiment;

    @Column(name = "source_page")
    private Integer sourcePage;

    /**
     * 근거가 시작하는 설명서 문장 번호 (0부터). 같은 표 칸 글이 여러 번 나와도 전후 비교가 이 제안의 자리를 찾게 한다 (이슈 #239). 이전 제안은
     * null
     */
    @Column(name = "source_line")
    private Integer sourceLine;

    @Column(name = "original_text", nullable = false, columnDefinition = "TEXT")
    private String originalText;

    @Column(name = "suggested_text", nullable = false, columnDefinition = "TEXT")
    private String suggestedText;

    @Column(name = "revision_reason", nullable = false, columnDefinition = "TEXT")
    private String revisionReason;

    /** 주된 수정 종류. 이슈 #56 이전에 만든 제안은 null */
    @Enumerated(EnumType.STRING)
    @Column(name = "change_type", length = 30)
    private ChangeType changeType;

    /** 바꾼 점, 줄바꿈으로 구분. 이슈 #56 이전에 만든 제안은 null */
    @Column(name = "change_notes", columnDefinition = "TEXT")
    private String changeNotes;

    @Builder
    private RevisionSuggestion(
            Document document,
            Question question,
            Experiment experiment,
            Integer sourcePage,
            Integer sourceLine,
            String originalText,
            String suggestedText,
            String revisionReason,
            ChangeType changeType,
            String changeNotes) {
        this.document = document;
        this.question = question;
        this.experiment = experiment;
        this.sourcePage = sourcePage;
        this.sourceLine = sourceLine;
        this.originalText = originalText;
        this.suggestedText = suggestedText;
        this.revisionReason = revisionReason;
        this.changeType = changeType;
        this.changeNotes = changeNotes;
    }

    /** 다시 만들기: 같은 실험·질문의 제안을 새 내용으로 바꾼다 (실험 x 질문에 하나뿐) */
    public void replace(
            Integer sourcePage,
            Integer sourceLine,
            String originalText,
            String suggestedText,
            String revisionReason,
            ChangeType changeType,
            String changeNotes) {
        this.sourcePage = sourcePage;
        this.sourceLine = sourceLine;
        this.originalText = originalText;
        this.suggestedText = suggestedText;
        this.revisionReason = revisionReason;
        this.changeType = changeType;
        this.changeNotes = changeNotes;
    }
}
