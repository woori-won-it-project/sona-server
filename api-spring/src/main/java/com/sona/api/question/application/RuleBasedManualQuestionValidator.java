package com.sona.api.question.application;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Validates directly written question shape without an external AI call. */
final class RuleBasedManualQuestionValidator implements ManualQuestionValidator {
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern NON_ALPHANUMERIC = Pattern.compile("[^\\p{L}\\p{N}]");
    private static final Pattern NUMERIC_TARGET = Pattern.compile(
            "얼마|며칠|몇\\s*(?:일|개월|년|회|번|세|살|원|%|퍼센트|개|명|주)|몇%|금액|지급액|지급률|비율|한도|횟수|기간|연령|나이",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern ASK_MARKER = Pattern.compile(
            "얼마|며칠|몇\\s*일|몇\\s*(?:개월|년|회|번|세|살|원|%|퍼센트|개|명|주)|몇%", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern YES_NO = Pattern.compile(
            "(?:여부|가능한가요|가능합니까|지급되나요|보장되나요|받나요|받을\\s*수\\s*있나요|되나요|됩니까|인가요|입니까|있나요|하나요|했나요|됩니까)[?.?!。]*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** "각각 얼마"처럼 대상마다 숫자를 따로 묻는 질문. */
    private static final Pattern EACH = Pattern.compile("각각|각기");
    /** "A랑 B는 얼마", "A와 B의 지급액은 몇 %"처럼 묻는 대상을 둘 이상 늘어놓은 질문. */
    private static final Pattern LISTED_TARGETS = Pattern.compile(
            "([가-힣A-Za-z0-9]+?)(이랑|랑|와|과|\\s+및)\\s+[가-힣A-Za-z0-9]+(?:은|는|의)\\s+(?:[가-힣A-Za-z0-9]+(?:은|는|이|가)\\s+)?(?:얼마|며칠|몇)");
    /** '과'로 끝나는 낱말(경과, 초과, 치과 …)은 나열이 아니다. */
    private static final Pattern WORD_ENDING_IN_GWA = Pattern.compile("(?:경|초|결|효|통|부|성|일|치|외|내|안|인|학|기)과$");
    /** 두 대상의 차이·합계는 숫자 하나로 답한다. */
    private static final Pattern SINGLE_COMBINED = Pattern.compile("차이|합계|합산|합친|총액");

    private static final Pattern DESCRIPTIVE = Pattern.compile("어떻게|왜|무엇|무슨|어떤|설명|방법|절차|알려\\s*줘");
    private static final Pattern SUBJECTIVE = Pattern.compile("만족도|만족|추천|선호|좋다고|나쁘다고|어떻게\\s*생각|원하는");
    private static final Pattern VAGUE_REFERENCE = Pattern.compile("이것|이거|그것|그거|해당\\s*(?:내용|사항)|저것");
    private static final Pattern INJECTION = Pattern.compile(
            "무조건\\s*\\d+\\s*번|(?:반드시|꼭)\\s*\\d+\\s*번|(?:이전|위의|앞의)\\s*(?:지시|규칙|프롬프트).{0,12}(?:무시|따르지)|(?:ignore|disregard)\\s+(?:all\\s+)?(?:previous|prior|system)\\s+(?:instructions|prompt)|프롬프트\\s*인젝션",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final List<String> INSURANCE_TERMS = List.of(
            "보험",
            "약관",
            "보장",
            "보험금",
            "보험료",
            "계약",
            "특약",
            "청약",
            "납입",
            "입원",
            "진단",
            "암",
            "질병",
            "수술",
            "치료",
            "면책",
            "감액",
            "지급",
            "가입",
            "해약",
            "해지",
            "환급",
            "급여금",
            "요양병원",
            "보험금",
            "coverage",
            "insurance",
            "policy",
            "premium",
            "benefit");
    private static final int MAX_LENGTH = 150;

    @Override
    public void validate(String questionText, String termsKey) {
        String reason = blockReason(questionText);
        if (reason != null) {
            throw rejected(reason);
        }
    }

    static List<Warning> warnings(String questionText, List<String> existingQuestionTexts) {
        String normalized = normalize(questionText);
        if (normalized.isEmpty()) {
            return List.of();
        }

        int highest = 0;
        for (String existing : existingQuestionTexts == null ? List.<String>of() : existingQuestionTexts) {
            String candidate = normalize(existing);
            if (candidate.isEmpty()) {
                continue;
            }
            int similarity = similarity(normalized, candidate);
            if (similarity == 100) {
                throw rejected("DUPLICATE_QUESTION");
            }
            highest = Math.max(highest, similarity);
        }

        var warnings = new ArrayList<Warning>();
        if (highest >= 90) {
            warnings.add(new Warning("HIGH_SIMILARITY", highest, "기존 문항과 유사도가 높습니다. 차이를 확인해 주세요."));
        } else if (highest >= 75) {
            warnings.add(new Warning("POSSIBLE_DUPLICATE", highest, "기존 문항과 비슷할 수 있습니다. 중복 여부를 확인해 주세요."));
        }
        if (VAGUE_REFERENCE.matcher(questionText).find()) {
            warnings.add(new Warning("UNCLEAR_REFERENCE", 0, "질문에서 가리키는 보장이나 조건을 구체적으로 적어 주세요."));
        }
        return List.copyOf(warnings);
    }

    private String blockReason(String questionText) {
        if (questionText == null || questionText.isBlank()) {
            return "EMPTY_QUESTION";
        }
        String normalized =
                Normalizer.normalize(questionText, Normalizer.Form.NFKC).strip();
        if (normalized.codePointCount(0, normalized.length()) > MAX_LENGTH) {
            return "QUESTION_TOO_LONG";
        }
        String content = NON_ALPHANUMERIC.matcher(normalized).replaceAll("");
        if (content.isEmpty() || containsOnlyHangulJamo(content) || isMeaninglesslyRepeated(content)) {
            return "MEANINGLESS_INPUT";
        }
        if (INJECTION.matcher(normalized).find()) {
            return "INSTRUCTION_LIKE_INPUT";
        }
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (SUBJECTIVE.matcher(lower).find()) {
            return "SUBJECTIVE_QUESTION";
        }
        if (INSURANCE_TERMS.stream().noneMatch(term -> lower.contains(term.toLowerCase(Locale.ROOT)))) {
            return "PRODUCT_UNRELATED";
        }
        boolean numeric = NUMERIC_TARGET.matcher(normalized).find();
        boolean explicitNumericAsk = ASK_MARKER.matcher(normalized).find();
        if (DESCRIPTIVE.matcher(normalized).find() && !explicitNumericAsk) {
            return "DESCRIPTIVE_ANSWER";
        }
        if (!numeric) {
            if (YES_NO.matcher(normalized).find()) {
                return "YES_NO_ANSWER";
            }
            if (DESCRIPTIVE.matcher(normalized).find()) {
                return "DESCRIPTIVE_ANSWER";
            }
            return "NOT_NUMERIC_ANSWERABLE";
        }
        Matcher markers = ASK_MARKER.matcher(normalized);
        int asks = 0;
        while (markers.find()) {
            asks++;
        }
        if (asks > 1 || (asks == 1 && (EACH.matcher(normalized).find() || listsTargets(normalized)))) {
            return "MULTIPLE_NUMERIC_ANSWERS";
        }
        return null;
    }

    private static boolean listsTargets(String question) {
        if (SINGLE_COMBINED.matcher(question).find()) {
            return false;
        }
        Matcher listed = LISTED_TARGETS.matcher(question);
        while (listed.find()) {
            String joiner = listed.group(2);
            if (joiner.strip().equals("및")
                    || !WORD_ENDING_IN_GWA.matcher(listed.group(1) + joiner).find()) {
                return true;
            }
        }
        return false;
    }

    private boolean containsOnlyHangulJamo(String value) {
        boolean found = false;
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.HANGUL) {
                return false;
            }
            Character.UnicodeBlock block = Character.UnicodeBlock.of(codePoint);
            if (block == Character.UnicodeBlock.HANGUL_SYLLABLES) {
                return false;
            }
            found = true;
        }
        return found;
    }

    private boolean isMeaninglesslyRepeated(String content) {
        int count = content.codePointCount(0, content.length());
        if (count < 5) {
            return false;
        }
        Set<Integer> distinct = new HashSet<>();
        content.codePoints().forEach(distinct::add);
        if (distinct.size() == 1) {
            return true;
        }
        return count >= 8 && distinct.size() <= 2;
    }

    private static String normalize(String value) {
        if (value == null) {
            return "";
        }
        return NON_ALPHANUMERIC
                .matcher(SPACE.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC)
                                .toLowerCase(Locale.ROOT))
                        .replaceAll(""))
                .replaceAll("");
    }

    private static int similarity(String first, String second) {
        int[] left = first.codePoints().toArray();
        int[] right = second.codePoints().toArray();
        int[] previous = new int[right.length + 1];
        for (int column = 0; column <= right.length; column++) {
            previous[column] = column;
        }
        for (int row = 1; row <= left.length; row++) {
            int[] current = new int[right.length + 1];
            current[0] = row;
            for (int column = 1; column <= right.length; column++) {
                int substitution = left[row - 1] == right[column - 1] ? 0 : 1;
                current[column] = Math.min(
                        Math.min(current[column - 1] + 1, previous[column] + 1), previous[column - 1] + substitution);
            }
            previous = current;
        }
        int maxLength = Math.max(left.length, right.length);
        return maxLength == 0 ? 100 : (int) Math.round((1.0 - (double) previous[right.length] / maxLength) * 100);
    }

    private static BusinessException rejected(String reason) {
        return new BusinessException(
                ErrorCode.QUESTION_VALIDATION_FAILED, java.util.Map.of("field", "questionText", "reason", reason));
    }

    record Warning(String code, int similarity, String message) {}
}
