package com.sona.api.global.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 주기 작업 (지금은 검수 단계별 건수 메트릭 집계 ReviewStageMetrics 하나) */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SchedulingConfig {}
