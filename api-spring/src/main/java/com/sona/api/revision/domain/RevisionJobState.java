package com.sona.api.revision.domain;

/**
 * 수정 제안 생성 작업 상태 (이슈 #114). PENDING(접수) → QUEUED(큐에 넣음) → RUNNING(만드는 중) → SUCCEEDED / FAILED.
 * 큐에 못 넣거나 실행이 끊기면 PENDING 으로 돌아가 다시 넣는다.
 */
public enum RevisionJobState {
    PENDING,
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED;

    public boolean active() {
        return this == PENDING || this == QUEUED || this == RUNNING;
    }
}
