package com.sona.api.revision.application;

/**
 * 작업 하나에서 할 일 (이슈 #114). 실제 구현은 {@link RevisionSuggestionService}. 큐·복구 테스트는 가짜로 바꿔 끼운다.
 *
 * @param <T> generate 결과 (save 에 넘긴다)
 */
interface RevisionWork<T> {
    /** 트랜잭션 없이 실행 (AI 호출). 업무 실패는 BusinessException */
    T generate(RevisionJobs.Job job);

    /** 작업 완료와 같은 트랜잭션에서 저장 */
    void save(RevisionJobs.Job job, T generated);
}
