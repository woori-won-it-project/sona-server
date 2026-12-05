package com.sona.api.persona.application;

import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.domain.Persona;

/**
 * AI 에게 주는 페르소나 소개 글. 나이(또는 나이대)·한 줄 소개(prompt)·이해 수준·성향.
 *
 * <p>읽고 메모할 때는 {@link #forReading} (메모 습관), 답할 때는 {@link #forAnswer} (답하는 습관) 를 쓴다.
 * 습관은 잘못된 내용을 넣지 않고 '무엇을 얼마나 적고 어떻게 떠올리는지'만 다르게 한다 (파일럿 확정 설정, 이슈 #30).
 */
public final class PersonaCard {

    private PersonaCard() {}

    public static String of(Persona p) {
        String who = p.getAge() != null ? p.getAge() + "세" : p.getAgeGroup().label();
        return "[당신은 이런 사람입니다]\n"
                + who + ". " + p.getPrompt() + "\n"
                + "보험 이해 수준: " + literacyText(p.getFinancialLiteracy()) + "\n"
                + "성향: " + p.getDisposition().sentence();
    }

    /** 읽고 메모할 때 쓰는 소개 글: 기본 소개 + 메모 습관 */
    public static String forReading(Persona p) {
        return of(p) + "\n메모 습관: " + memoHabit(p.getFinancialLiteracy());
    }

    /**
     * 메모할 글에 '⚠' 경고 줄이 있을 때만 메모 습관 뒤에 붙이는 문장 (중·하). 경고문이 없는 원래 설명서에도 붙였더니
     * 중이 수정 전부터 숫자를 덜 적었다 (EVIDENCE.md 8-45). 상은 원래 다 적으므로 없다.
     */
    public static String withWarnClause(String readingCard, FinancialLiteracy literacy, String text) {
        String clause = warnClause(literacy);
        return clause != null && text.contains("⚠") ? readingCard + " " + clause : readingCard;
    }

    /** 답할 때 쓰는 소개 글: 기본 소개 + 답하는 습관 (상·하) */
    public static String forAnswer(Persona p) {
        String habit = answerHabit(p.getFinancialLiteracy());
        return habit == null ? of(p) : of(p) + "\n답하는 습관: " + habit;
    }

    static String memoHabit(FinancialLiteracy literacy) {
        return switch (literacy) {
            case HIGH ->
                "본 글의 숫자·금액·기간·조건·예외(예시 표의 금액과 비율 포함)를 빠짐없이 정확하게, 글자 수 한도를 거의 다 채워 항목별로 정리한다."
                        + " 비슷한 항목끼리 헷갈리지 않게 구분해 적는다.";
            case MEDIUM ->
                "무엇을 보장하고 어떤 경우에 못 받거나 덜 받는지 같은 큰 줄기(개념) 위주로 적는다."
                        + " 숫자는 가장 인상 깊은 2~3개만 정확히 적고, 나머지 숫자는 적지 않거나 '한도가 있다', '처음엔 덜 준다' 정도로만 적는다.";
            case LOW ->
                "무엇을 보장하는 보험인지, 못 받을 수도 있다는 점 같은 큰 줄기 몇 가지만 짧게 적는다."
                        + " 눈에 잘 띄고 이해한 숫자가 있으면 한 가지 정도는 해당 보장·조건과 함께 정확히 적는다. 나머지는 대략적인 내용만 남긴다.";
        };
    }

    static String warnClause(FinancialLiteracy literacy) {
        return switch (literacy) {
            case HIGH -> null;
            case MEDIUM -> "단, ⚠️처럼 크게 강조된 경고문은 눈에 띄어 기억하지만, 숫자까지 적는 것은 그중 한두 개뿐이다.";
            case LOW -> "단, ⚠️처럼 크게 강조된 경고문은 '이런 경고가 있었다'는 정도로 기억하고, 숫자는 한두 개만 기억에 남는다.";
        };
    }

    static String answerHabit(FinancialLiteracy literacy) {
        return switch (literacy) {
            case HIGH ->
                "질문마다 메모의 숫자·기간·조건을 하나씩 대조해서, 메모와 정확히 맞는 보기를 고른다."
                        + " 메모에 비슷한 항목이 여러 개 있으면 질문이 묻는 대상(주계약·특약, 급여·비급여 등)에 해당하는 것을 고른다.";
            case MEDIUM -> null;
            case LOW -> "메모에 있는 내용은 메모대로 고르고, 메모에 없는 세부 조건은 모르는 것이니 보기 중 하나를 감으로 고른다.";
        };
    }

    private static String literacyText(FinancialLiteracy literacy) {
        return switch (literacy) {
            case HIGH -> "보험 용어와 조건을 대체로 정확히 이해하는 편";
            case MEDIUM -> "보험 용어를 대략적으로만 아는 편";
            case LOW -> "보험 용어를 잘 모르고, 비슷한 일상 말로 짐작하는 편";
        };
    }
}
