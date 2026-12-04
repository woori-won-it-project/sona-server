package com.sona.api.experiment.domain;

import com.sona.api.document.domain.Document;
import com.sona.api.global.entity.BaseCreatedEntity;
import com.sona.api.persona.domain.ReviewPersona;
import com.sona.api.question.domain.Answer;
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
import java.util.List;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 실험 1회 x 페르소나 1명 x 질문 1개의 응답과 채점 결과. 리포트 집계의 기본 단위. */
@Getter
@Entity
@Table(
        name = "experiment_responses",
        uniqueConstraints = @UniqueConstraint(columnNames = {"experiment_id", "review_persona_id", "question_id"}))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ExperimentResponse extends BaseCreatedEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "experiment_id", nullable = false)
    private Experiment experiment;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "review_persona_id", nullable = false)
    private ReviewPersona reviewPersona;

    /** 페르소나가 답할 때 읽은 문서 (보통 그 실험의 상품설명서) */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "document_id", nullable = false)
    private Document document;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "question_id", nullable = false)
    private Question question;

    @Enumerated(EnumType.STRING)
    @Column(name = "selected_answer", length = 10)
    private Answer selectedAnswer;

    /** 3지선다로 고른 보기 (A/B/C). 예/아니요 응답이면 null */
    @Column(name = "selected_option", length = 1)
    private String selectedOption;

    @Column(name = "response_reason", columnDefinition = "TEXT")
    private String responseReason;

    @Enumerated(EnumType.STRING)
    @Column(name = "grading_result", length = 20)
    private GradingResult gradingResult;

    @Column(name = "evidence_page")
    private Integer evidencePage;

    @Column(name = "evidence_text", columnDefinition = "TEXT")
    private String evidenceText;

    /** 이 질문의 정답 근거 문장을 하나라도 읽었나 (이슈 #50). 핵심 문구가 없는 질문이거나 예전 실험이면 null */
    @Column(name = "evidence_seen")
    private Boolean evidenceSeen;

    /** 이 문항에 답할 때 본 메모 줄 번호 (1부터, 쉼표 구분). 예전 실험이면 null */
    @Column(name = "memo_lines", length = 100)
    private String memoLines;

    @Builder
    private ExperimentResponse(
            Experiment experiment,
            ReviewPersona reviewPersona,
            Document document,
            Question question,
            Answer selectedAnswer,
            String selectedOption,
            String responseReason,
            GradingResult gradingResult,
            Integer evidencePage,
            String evidenceText,
            Boolean evidenceSeen,
            List<Integer> memoLines) {
        this.experiment = experiment;
        this.reviewPersona = reviewPersona;
        this.document = document;
        this.question = question;
        this.selectedAnswer = selectedAnswer;
        this.selectedOption = selectedOption;
        this.responseReason = responseReason;
        this.gradingResult = gradingResult;
        this.evidencePage = evidencePage;
        this.evidenceText = evidenceText;
        this.evidenceSeen = evidenceSeen;
        this.memoLines = memoLines == null
                ? null
                : String.join(",", memoLines.stream().map(String::valueOf).toList());
    }

    /** 본 메모 줄 번호. 이 칸이 생기기 전 응답이면 null, 본 줄이 없으면 빈 목록 */
    public List<Integer> memoLineNumbers() {
        if (memoLines == null) {
            return null;
        }
        if (memoLines.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(memoLines.split(","))
                .map(String::strip)
                .filter(s -> s.matches("[0-9]+"))
                .map(Integer::valueOf)
                .toList();
    }

    /** 오해로 세는 응답인지: 오답 또는 판단 불가 */
    public boolean isMisunderstood() {
        return gradingResult == GradingResult.INCORRECT || gradingResult == GradingResult.UNDETERMINED;
    }
}
