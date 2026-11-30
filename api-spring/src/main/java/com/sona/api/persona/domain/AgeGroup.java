package com.sona.api.persona.domain;

/**
 * personas.age_group: 나이대 (spec 4.7.1).
 *
 * <p>기억 용량 배수 {@link #memoryFactor()}: 보험연구원 『2019 보험소비자 설문조사』 '가입한 보험의 보장내용을 알고 있다'
 * 응답률(20대 47.7 · 40대 66.9 · 60대 이상 37.4%)을 40대 기준으로 나눈 값. 메모 한도와 '질문 관련 내용을 볼 확률'에 곱한다
 * (파일럿 EVIDENCE.md 8-36 · 8-39, 이슈 #30).
 */
public enum AgeGroup {
    TWENTIES("20대", 0.71),
    FORTIES("40대", 1.0),
    SIXTIES("60대", 0.56);

    private final String label;
    private final double memoryFactor;

    AgeGroup(String label, double memoryFactor) {
        this.label = label;
        this.memoryFactor = memoryFactor;
    }

    public String label() {
        return label;
    }

    public double memoryFactor() {
        return memoryFactor;
    }
}
