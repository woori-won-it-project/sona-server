package com.sona.api.persona.engine;

import com.sona.api.persona.domain.Disposition;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 문장 하나가 읽힐 확률 (파일럿 config/reading_rules.yaml, 모두 가정값).
 * 읽힘 확률 = (0.70 + 0.25 x 꼼꼼함) x 위치 x 형식 x 종류, 최대 1.
 * 기본값 0.70 은 목표 정답률(하 40 · 중 60 · 상 80%대)에 맞춘 값 (EVIDENCE.md 8-10, 이전 0.55).
 */
public final class ReadingRules {

    static final double BUDGET_BASE = 0.70;
    static final double BUDGET_SLOPE = 0.25;
    /** 글의 앞 30% 는 위치 가중치 1.0, 끝으로 갈수록 0.7 까지 줄어든다 */
    static final double POSITION_FULL_UNTIL = 0.30;

    static final double POSITION_END_FACTOR = 0.70;
    static final double HEADING_FACTOR = 1.3;
    /** 괄호 안 문장·각주·※ 문장 */
    static final double ASIDE_FACTOR = 0.5;

    static final double COVERAGE_FACTOR = 1.2;
    static final double COVERAGE_OPTIMISTIC_FACTOR = 1.4;
    static final double EXCEPTION_BASE = 0.6;
    static final double EXCEPTION_SLOPE = 0.4;
    static final double EXCEPTION_CAUTIOUS_EXTRA = 1.2;

    static final List<String> COVERAGE_WORDS = List.of("지급", "보장", "드립니다", "드려요", "받을 수", "나옵니다");
    static final List<String> EXCEPTION_WORDS = List.of("다만", "제외", "지급하지", "감액", "면책", "않습니다", "한하여", "경우에 한", "보장하지");

    private static final Pattern HEADING_SENTENCE = Pattern.compile("^제\\s*\\d+\\s*조\\s*【[^】]+】$");
    private static final Pattern BRACKET_HEAD = Pattern.compile("^\\[[^\\]]+\\].*");

    private ReadingRules() {}

    public static double probability(int index, int total, String sentence, double diligence, Disposition disposition) {
        return probability(index, total, sentence, diligence, disposition, 0.0);
    }

    /**
     * @param readBonus 금융지식 단계별 읽기 보정 (상 +0.2 · 중 +0.1 · 하 0). 기본값(0.70 + 0.25 x 꼼꼼함)에 더한다 (파일럿 read_bonus)
     */
    public static double probability(
            int index, int total, String sentence, double diligence, Disposition disposition, double readBonus) {
        double budget = BUDGET_BASE + BUDGET_SLOPE * diligence + readBonus;
        double pos = total > 1 ? (double) index / (total - 1) : 0.0;
        double position = pos <= POSITION_FULL_UNTIL
                ? 1.0
                : 1.0 - (1.0 - POSITION_END_FACTOR) * (pos - POSITION_FULL_UNTIL) / (1.0 - POSITION_FULL_UNTIL);
        double form = switch (format(sentence)) {
            case HEADING -> HEADING_FACTOR;
            case ASIDE -> ASIDE_FACTOR;
            case NORMAL -> 1.0;
        };
        double kind = switch (kind(sentence)) {
            case COVERAGE -> disposition == Disposition.OPTIMISTIC ? COVERAGE_OPTIMISTIC_FACTOR : COVERAGE_FACTOR;
            case EXCEPTION ->
                (EXCEPTION_BASE + EXCEPTION_SLOPE * diligence)
                        * (disposition == Disposition.CAUTIOUS ? EXCEPTION_CAUTIOUS_EXTRA : 1.0);
            case OTHER -> 1.0;
        };
        return Math.min(1.0, budget * position * form * kind);
    }

    /** 괄호·각주·※ 문장인지 (잘 안 읽히는 형식). 리포트가 근거 문장 옆에 '괄호 안 문장' 표시를 붙일 때 쓴다 */
    public static boolean isAside(String sentence) {
        return format(sentence) == Format.ASIDE;
    }

    /** 형식 가중치: 내용 단위를 볼 확률에도 같은 값을 쓴다 ({@link PersonaReader}) */
    static double formFactor(String sentence) {
        return switch (format(sentence)) {
            case HEADING -> HEADING_FACTOR;
            case ASIDE -> ASIDE_FACTOR;
            case NORMAL -> 1.0;
        };
    }

    enum Format {
        HEADING,
        ASIDE,
        NORMAL
    }

    enum Kind {
        COVERAGE,
        EXCEPTION,
        OTHER
    }

    static Format format(String s) {
        // '⚠️ 꼭 확인하세요' 같은 경고 줄은 제목·경고 형식으로 본다 (설명서 수정 규칙 2, 이슈 #30)
        boolean heading = s.stripLeading().startsWith("⚠")
                || HEADING_SENTENCE.matcher(s).matches()
                || s.endsWith("?")
                || (s.startsWith("[") && s.endsWith("]"))
                || (BRACKET_HEAD.matcher(s).matches() && s.length() < 40)
                || (s.startsWith("※") && s.length() <= 25);
        if (heading) {
            return Format.HEADING;
        }
        if (s.startsWith("(") || s.startsWith("※") || s.startsWith("（")) {
            return Format.ASIDE;
        }
        return Format.NORMAL;
    }

    /** 예외 문장이 우선 (예: "다만 ... 50%를 지급") */
    static Kind kind(String s) {
        if (EXCEPTION_WORDS.stream().anyMatch(s::contains)) {
            return Kind.EXCEPTION;
        }
        if (COVERAGE_WORDS.stream().anyMatch(s::contains)) {
            return Kind.COVERAGE;
        }
        return Kind.OTHER;
    }
}
