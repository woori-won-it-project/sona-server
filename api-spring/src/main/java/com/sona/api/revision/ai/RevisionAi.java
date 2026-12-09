package com.sona.api.revision.ai;

import com.sona.api.revision.domain.ChangeType;
import java.util.List;

/** 수정 제안 문장을 만드는 AI 작업. 실제 구현 {@link LlmRevisionAi}, mock 프로필·테스트는 {@link MockRevisionAi} */
public interface RevisionAi {

    /**
     * 근거 문장 하나를 고쳐 쓴다.
     *
     * @param problems 이전 수정안이 코드 검사에서 걸린 문제. 처음이면 빈 목록
     */
    Draft suggest(RevisionInput input, List<String> problems);

    /**
     * 수정 제안에 넣을 재료
     *
     * @param original 고칠 근거 문장
     * @param before 근거 문장 바로 앞 문장 (참고용, 없으면 빈 글)
     * @param after 근거 문장 바로 뒤 문장 (참고용, 없으면 빈 글)
     * @param aside 근거 문장이 괄호·※ 주석 안에 있나
     * @param readCount 근거 문장을 읽은 사람 수. 기록이 없으면 null
     * @param misreads 틀린 원인과 고른 보기를 사람이 읽는 글로 정리한 것
     * @param keyPhrases 글자 그대로 남겨야 할 핵심 문구
     * @param warningAllowed '⚠️ 꼭 확인하세요:' 경고 줄을 써도 되나 (규칙 9)
     * @param tableCell 근거가 표 안의 칸인가. 그러면 문장으로 바꾸지 않고 칸 안 표현만 다듬고, 알릴 내용은 표 아래 '주)' 한 줄로
     * @param benefit 근거가 속한 급부 이름 (표의 "■ 급부명" 줄). 모르면 빈 글 (이슈 #229)
     * @param previous 재실험이면 이전 회차에 같은 문항으로 만든 제안. 첫 실험이거나 이전 제안이 없으면 null (이슈 #236)
     */
    record RevisionInput(
            String questionText,
            String correctAnswer,
            String original,
            String before,
            String after,
            boolean aside,
            Integer readCount,
            int personaCount,
            String misreads,
            List<String> keyPhrases,
            boolean warningAllowed,
            boolean tableCell,
            String benefit,
            Previous previous) {

        /** 이전 회차 제안이 없을 때 (첫 실험) */
        public RevisionInput(
                String questionText,
                String correctAnswer,
                String original,
                String before,
                String after,
                boolean aside,
                Integer readCount,
                int personaCount,
                String misreads,
                List<String> keyPhrases,
                boolean warningAllowed,
                boolean tableCell,
                String benefit) {
            this(
                    questionText,
                    correctAnswer,
                    original,
                    before,
                    after,
                    aside,
                    readCount,
                    personaCount,
                    misreads,
                    keyPhrases,
                    warningAllowed,
                    tableCell,
                    benefit,
                    null);
        }
    }

    /**
     * 이전 회차 제안 (이슈 #236). 재실험 리포트에서 제안을 다시 만들면 이 글을 기준으로 한 번 더 다듬는다.
     *
     * @param text 이전 제안 글. 표 칸이면 표 아래 '주)' 줄만, 본문이면 고친 글 전체
     * @param applied 이번 실험 문서에 이 글이 그대로 들어 있나. 그러면 [고칠 문장](표 칸이면 이전 주))이 곧 이 글이다
     */
    record Previous(String text, boolean applied) {}

    /**
     * AI 가 낸 수정안
     *
     * @param revised 고친 문장 (원문 자리를 그대로 바꿔 넣을 글)
     * @param changeType 주된 수정 종류
     * @param reason 왜 이렇게 고쳤나 (담당자에게 보여 줄 한두 문장)
     * @param changes 바꾼 점 한 줄씩
     */
    record Draft(String revised, ChangeType changeType, String reason, List<String> changes) {}
}
