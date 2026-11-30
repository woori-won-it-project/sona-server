package com.sona.api.persona.domain;

/**
 * personas.household: 가구 형태 (고정 패널의 분류 축, 2026-11-30 이슈 #30).
 * NVIDIA Nemotron-Personas-Korea 의 가구 형태 39종을 세 그룹으로 묶은 것. 점수 계산에는 쓰지 않고 결과를 나눠 보는 데만 쓴다.
 */
public enum Household {
    SINGLE("1인 가구"),
    FAMILY("그 외 가족 동거"),
    WITH_CHILDREN("자녀 있는 가구");

    private final String label;

    Household(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
