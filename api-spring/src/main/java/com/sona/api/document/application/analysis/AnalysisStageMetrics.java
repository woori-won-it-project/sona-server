package com.sona.api.document.application.analysis;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Map;

/**
 * sona.analysis.stage (Timer, 태그 pipeline·stage·outcome): 문서 분석 단계별 소요 시간. SLO 버킷은 application.yml (1s~300s).
 *
 * <ul>
 *   <li>pipeline: pdf / section (이슈 #107). 두 방식을 같은 패널에서 나란히 본다
 *   <li>stage: 서비스의 고정 단계 이름(PRODUCT_ANALYSIS, DISPUTE_SEARCH, SECTION_SCOPE, QUESTION_GENERATION ...)만 쓴다. 검수·회원 ID 는 태그로 쓰지
 *       않는다
 *   <li>outcome: 실패한 단계만 failure, 나머지(실패 뒤 되돌리기 RECOVERY 포함)는 success
 * </ul>
 */
public final class AnalysisStageMetrics {
    static final String NAME = "sona.analysis.stage";
    static final String PIPELINE_PDF = "pdf";
    static final String PIPELINE_SECTION = "section";

    private final MeterRegistry registry;

    public AnalysisStageMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** failedStage: 실패한 단계 이름, 성공했으면 null */
    void record(String pipeline, Map<String, Long> stagesMs, String failedStage) {
        stagesMs.forEach((stage, ms) -> Timer.builder(NAME)
                .description("문서 분석 단계별 소요 시간")
                .tag("pipeline", pipeline)
                .tag("stage", stage)
                .tag("outcome", stage.equals(failedStage) ? "failure" : "success")
                .register(registry)
                .record(Duration.ofMillis(ms)));
    }
}
