package com.sona.api.persona.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 미리 정해 둔 페르소나 (예: 보장 요약형). 서비스에서는 읽기만 한다. */
@Getter
@Entity
@Table(name = "personas")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Persona {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "financial_literacy", nullable = false, length = 20)
    private FinancialLiteracy financialLiteracy;

    @Column(name = "reading_behavior", nullable = false, columnDefinition = "TEXT")
    private String readingBehavior;

    @Column(columnDefinition = "TEXT")
    private String description;

    /** AI 에게 주는 성격 설명. API 응답에는 넣지 않는다. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String prompt;

    /** 나이대 (spec 4.7.1) */
    @Enumerated(EnumType.STRING)
    @Column(name = "age_group", nullable = false, length = 10)
    private AgeGroup ageGroup;

    /** 꼼꼼함 0~1. 읽는 문장 양, 핵심 내용을 놓칠 확률, 메모 글자 수를 정한다 */
    @Column(nullable = false, precision = 3, scale = 2)
    private BigDecimal diligence;

    /** 정보 경로: 설명서 직접 / 설계사 설명 */
    @Enumerated(EnumType.STRING)
    @Column(name = "info_path", nullable = false, length = 20)
    private InfoPath infoPath;

    /** 성향: 낙관 / 신중 */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Disposition disposition;

    // ---- 고정 패널 인물 정보 (2026-11-30, 이슈 #30). 예전 카탈로그 페르소나는 비어 있다 ----

    /** 실제 나이. 있으면 AI 소개 글에 나이대 대신 쓴다 */
    private Integer age;

    @Column(length = 10)
    private String sex;

    @Column(length = 30)
    private String education;

    @Column(length = 100)
    private String occupation;

    /** 가구 형태 (분류용, 점수 계산에는 쓰지 않음) */
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private Household household;

    /** 개인 금융지식 점수 = 나이대 점수 + 학력 보정 + 개인차. 같은 단계 안에서 내용 놓치기를 미세 보정한다 */
    @Column(name = "fin_score", precision = 4, scale = 1)
    private BigDecimal finScore;
}
