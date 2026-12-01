package com.sona.api.revision.domain;

/** 수정 제안이 주로 어떻게 고쳤나 (화면 라벨). 설명서 수정 규칙 (SPEC 7.6) 과 짝을 이룬다 */
public enum ChangeType {
    /** 규칙 2: 많이 틀린 한도·예외를 '⚠️ 꼭 확인하세요:' 로 먼저 알림 */
    WARNING_FIRST,
    /** 규칙 3: 괄호·※ 주석 속 예외를 본문으로 꺼냄 */
    UNHIDE,
    /** 규칙 4: 긴 문장을 짧게 나눔 */
    SPLIT,
    /** 규칙 5: 어려운 용어 뒤에 쉬운 풀이를 붙임 */
    PLAIN_TERM,
    /** 그 밖에 말투·순서를 다듬음 */
    REWORD
}
