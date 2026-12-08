package com.sona.api.experiment.application;

import com.sona.api.persona.engine.ContentUnit;
import com.sona.api.persona.engine.ReadingRules;
import com.sona.api.persona.engine.SentenceSplitter;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 분석 리포트 계산 규칙 (이슈 #50). DB 를 보지 않는 순수 계산이라 따로 두고 단위 테스트한다.
 * 기준은 팀이 확인한 리포트 목업(파일럿 WON 암보험 81명 실험)과 같다.
 */
public final class ReportCalculator {

    /** 문항 상태: 정답률 50% 미만 위험, 80% 미만 주의, 그 이상 양호 */
    public enum Level {
        RISK,
        CAUTION,
        GOOD
    }

    /**
     * 한 사람이 한 문항을 맞히거나 틀린 원인.
     * 틀림: 근거 문장을 못 봄 → 봤지만 메모에 정답이 없음 → 메모에 정답이 있었는데 틀림 순서로 가른다.
     * 맞음: 메모에 정답이 있었나로 가른다 (없는데 맞혔으면 찍었을 수 있음).
     * UNKNOWN: 근거를 봤는지 기록이 없는 예전 실험의 오답
     */
    public enum Cause {
        NOT_SEEN,
        NOT_REMEMBERED,
        REMEMBERED_BUT_WRONG,
        CORRECT_FROM_MEMO,
        CORRECT_WITHOUT_MEMO,
        UNKNOWN
    }

    static final double RISK_BELOW = 50.0;
    static final double CAUTION_BELOW = 80.0;

    /** 숫자 + 바로 뒤 한 글자 (예: '1,000만원' → '1000만', '120일' → '120일') */
    private static final Pattern NUMBER_HEAD = Pattern.compile("(\\d+)(\\D?)");

    private static final Pattern NUMERIC_ANSWER =
            Pattern.compile("[0-9]+(?:\\.[0-9]+)?(?:개월|영업일|차년도|퍼센트|만원|억원|원|일|년|세|회|배|%)");

    private ReportCalculator() {}

    public static Level level(double accuracy) {
        if (accuracy < RISK_BELOW) {
            return Level.RISK;
        }
        return accuracy < CAUTION_BELOW ? Level.CAUTION : Level.GOOD;
    }

    /** a / b x 100, 소수 첫째 자리. b 가 0 이면 0 */
    public static double percent(long a, long b) {
        return b == 0 ? 0.0 : Math.round(a * 1000.0 / b) / 10.0;
    }

    /**
     * 메모에 정답이 남았나. 띄어쓰기·쉼표를 무시하고 정답 보기 글이 그대로 있거나,
     * 정답에 숫자가 있으면 '숫자 + 바로 뒤 한 글자'가 있으면 남은 것으로 본다 ('500만원' 정답에 메모 '500만').
     */
    public static boolean inMemo(String memo, String correctText) {
        if (memo == null || correctText == null || correctText.isBlank()) {
            return false;
        }
        String m = normalize(memo);
        String c = normalize(correctText);
        if (m.contains(c)) {
            return true;
        }
        Matcher head = NUMBER_HEAD.matcher(c);
        return head.find() && m.contains(head.group(1) + head.group(2));
    }

    public static Cause cause(boolean correct, Boolean evidenceSeen, boolean inMemo) {
        if (correct) {
            return inMemo ? Cause.CORRECT_FROM_MEMO : Cause.CORRECT_WITHOUT_MEMO;
        }
        if (evidenceSeen == null) {
            return inMemo ? Cause.REMEMBERED_BUT_WRONG : Cause.UNKNOWN;
        }
        if (!evidenceSeen) {
            return Cause.NOT_SEEN;
        }
        return inMemo ? Cause.REMEMBERED_BUT_WRONG : Cause.NOT_REMEMBERED;
    }

    /** 정답 근거 문장: 핵심 문구가 처음 나오는 문장과 그 문장이 괄호·주석인지 */
    public record EvidenceSentence(String text, boolean aside) {}

    /** 문장이 끝난 줄: "~다." "~요." "~음/함/됨/임" 이나 마침표·물음표·닫는 괄호로 끝난다 */
    private static final java.util.regex.Pattern SENTENCE_END =
            java.util.regex.Pattern.compile("(?:[다요음함됨임]\\.?|[.?!)」』])\\s*$");

    /** 근거 문장을 잇는 최대 줄 수 (앞뒤 각각) */
    static final int MAX_JOINED_LINES = 3;

    /** 저장된 근거가 설명서에 그대로 있어야 한다. PDF 줄바꿈은 ContentUnit의 위치 탐색이 처리한다. */
    public static EvidenceSentence evidence(String guideText, List<String> keyPhrases) {
        return evidence(guideText, keyPhrases, null);
    }

    static EvidenceSentence evidence(String guideText, List<String> keyPhrases, String correctAnswer) {
        return evidence(guideText, keyPhrases, correctAnswer, null);
    }

    /** @param questionText 같은 근거 글이 여러 급부에 반복될 때 질문에 맞는 급부의 자리를 고른다 (이슈 #218) */
    static EvidenceSentence evidence(
            String guideText, List<String> keyPhrases, String correctAnswer, String questionText) {
        if (guideText == null) {
            return null;
        }
        EvidenceSpan span = evidenceSpan(SentenceSplitter.split(guideText), keyPhrases, correctAnswer, questionText);
        return span == null ? null : new EvidenceSentence(span.text(), span.aside());
    }

    /** 근거 문장과 그 문장이 걸친 줄 번호 (설명서 줄 목록 기준, start·end 포함). 전후 비교가 두 문서의 같은 자리를 찾을 때 쓴다 */
    record EvidenceSpan(int start, int end, String text, boolean aside) {}

    static EvidenceSpan evidenceSpan(List<String> sentences, List<String> keyPhrases, String correctAnswer) {
        return evidenceSpan(sentences, keyPhrases, correctAnswer, null);
    }

    static EvidenceSpan evidenceSpan(
            List<String> sentences, List<String> keyPhrases, String correctAnswer, String questionText) {
        if (sentences == null || keyPhrases == null || keyPhrases.isEmpty()) {
            return null;
        }
        ContentUnit unit = ContentUnit.of("evidence", keyPhrases, sentences, questionText);
        int anchor = unit.anchor();
        if (anchor < 0) {
            return null;
        }

        // 줄을 건너는 근거가 표 칸에 딱 맞으면 옆 칸을 이어 붙이지 않는다.
        int end = unit.anchorEnd();
        boolean spans = end > anchor;
        int start = anchor;
        while (!(spans && unit.anchorAtLineStart())
                && start > 0
                && anchor - start < MAX_JOINED_LINES
                && !sentences.get(start).startsWith("■")
                && !SENTENCE_END.matcher(sentences.get(start - 1)).find()) {
            start--;
        }
        StringBuilder text = new StringBuilder(String.join(" ", sentences.subList(start, end + 1)));
        int last = end;
        for (int j = end + 1;
                j < Math.min(sentences.size(), end + 1 + MAX_JOINED_LINES)
                        && !(spans && unit.anchorAtLineEnd())
                        && !sentences.get(j).startsWith("■")
                        && (unclosed(text) || !SENTENCE_END.matcher(text).find());
                j++) {
            text.append(' ').append(sentences.get(j));
            last = j;
        }
        String sentence = text.toString();
        if (correctAnswer != null && !containsNumericAnswer(sentence, correctAnswer)) {
            return null;
        }
        return new EvidenceSpan(start, last, sentence, ReadingRules.isAside(sentences.get(anchor)));
    }

    private static boolean containsNumericAnswer(String sentence, String correctAnswer) {
        String value = normalize(correctAnswer).replace("퍼센트", "%");
        if (!NUMERIC_ANSWER.matcher(value).matches()) {
            return true;
        }
        // 15만원이나 0.5만원 안에 들어 있는 5만원은 근거가 아니다.
        var answer = Pattern.compile("(?<![0-9])(?<![0-9]\\.)" + Pattern.quote(value));
        return answer.matcher(normalize(sentence).replace("퍼센트", "%")).find();
    }

    private static boolean unclosed(CharSequence s) {
        long open = s.chars().filter(ch -> ch == '(').count();
        long close = s.chars().filter(ch -> ch == ')').count();
        return open > close;
    }

    private static String normalize(String s) {
        return s.replaceAll("[\\s,]", "");
    }
}
