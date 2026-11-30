package com.sona.api.persona.engine;

import com.sona.api.persona.domain.Disposition;
import com.sona.api.persona.domain.FinancialLiteracy;

/**
 * 읽기 규칙에 필요한 페르소나 값만 모은 것. seed 는 페르소나 id (같은 사람은 언제나 같은 방식으로 읽는다).
 *
 * @param memoryFactor 나이대 기억 용량 배수 ({@code AgeGroup.memoryFactor}). 메모 한도와 내용을 볼 확률에 곱한다
 * @param finDelta 개인 금융지식 점수 - 같은 단계 평균, 을 100 으로 나눈 값. 내용을 볼 확률에 더한다 (없으면 0)
 */
public record PersonaProfile(
        long seed,
        FinancialLiteracy literacy,
        double diligence,
        Disposition disposition,
        double memoryFactor,
        double finDelta) {

    /** 나이·개인 점수 보정이 없는 사람 (테스트·예전 카탈로그용) */
    public PersonaProfile(long seed, FinancialLiteracy literacy, double diligence, Disposition disposition) {
        this(seed, literacy, diligence, disposition, 1.0, 0.0);
    }
}
