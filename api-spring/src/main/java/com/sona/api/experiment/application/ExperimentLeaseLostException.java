package com.sona.api.experiment.application;

/**
 * 이번 실행이 실험을 더는 맡고 있지 않다 (이슈 #187). lease 가 지나 복구가 다시 발행했거나 다른 서버가 맡은 경우. 이 실행은 저장·완료·실패를 하지
 * 않고 멈춘다 (새 실행의 결과를 덮지 않게).
 */
public class ExperimentLeaseLostException extends RuntimeException {
    public ExperimentLeaseLostException(long experimentId) {
        super("실험 실행 lease 를 잃었습니다. experimentId=" + experimentId);
    }
}
