package com.sona.api.revision.application;

import java.util.UUID;

/** 새 수정 제안 작업이 커밋됐다 (이슈 #114). 스레드 실행만 받아서 바로 돌린다. RabbitMQ 는 발행 스케줄러가 DB 에서 가져간다 */
record RevisionJobRequested(UUID jobId) {}
