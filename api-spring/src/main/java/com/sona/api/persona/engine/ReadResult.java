package com.sona.api.persona.engine;

import java.util.List;

/**
 * 한 페르소나가 실제로 본 글과, 무엇을 덜어 냈는지 기록.
 *
 * @param seenText 실제로 본 글 (놓친 문장 빠짐, 긴 문장 잘림, 어려운 용어 □□)
 * @param memoBudget 메모 글자 수 한도
 * @param seenUnits 근거 문장(그 내용의 핵심 문구가 나오는 문장)을 하나라도 읽은 내용 단위 key. 문장 자르기·용어 가리기 전 기준.
 *     리포트의 '틀린 원인'에서 '근거를 못 봄'을 가르는 데 쓴다 (이슈 #50)
 */
public record ReadResult(
        String seenText,
        int readCount,
        int totalSentences,
        List<String> missedUnits,
        int cutSentences,
        List<String> maskedTerms,
        int memoBudget,
        List<String> seenUnits) {}
