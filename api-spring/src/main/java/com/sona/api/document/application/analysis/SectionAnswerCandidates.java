package com.sona.api.document.application.analysis;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * section 방식 정답 후보 사실 추출 (이슈 #84, 3-2). GPT 전에 코드로 고른다.
 *
 * <p>두 종류를 뽑는다. 한 문장이 둘 다일 수 있다.
 *
 * <ul>
 *   <li>숫자 후보: 숫자+단위(일·년·%·회·원·만원)가 있고, 그 숫자가 고른 글(페르소나가 읽는 13,000자) 안에서 1~3번만 나오는 문장. 업계 공통
 *       숫자(설정, 기본 90일)는 뺀다
 *   <li>조건·예외 후보: 지급제한·감액·예외 표현({@link #RULE_MARKERS}, 띄어쓰기 무시)이 있는 문장. 조건·예외형·대상형 문항의 재료
 * </ul>
 *
 * 환급률·보험료·해약환급금 문장은 둘 다에서 뺀다.
 *
 * <p>문장: 줄을 이어 붙이다가 "~다."(음·함·임 포함)나 ")" 로 끝나는 줄에서 끊는다. 숫자가 있는 짧은(40자 이하) 표 줄은 조사로 끝나지 않으면
 * 그 줄에서 끊는다.
 */
final class SectionAnswerCandidates {
    static final int MAX_OCCURRENCES = 3;
    static final int SHORT_TABLE_LINE = 40;
    static final List<String> EXCLUDED_KEYWORDS = List.of("환급률", "보험료", "해약환급금");
    static final Pattern NUMBER_WITH_UNIT =
            Pattern.compile("(?<!\\d)(?<!\\d[.,])\\d[\\d,]*(?:\\.\\d+)?\\s*(?:일|년|%|회|[천백만억]*원)");
    private static final Pattern SENTENCE_END = Pattern.compile(".*(?:(?:다|음|함|임)\\.?|\\))\\s*$");
    private static final Pattern ENDS_WITH_PARTICLE = Pattern.compile(".*[가-힣]{2,}(?:은|는|이|가|을|를|에)\\s*$");

    /** 지급제한·감액·예외 표현 (공백을 뺀 글로 비교) */
    static final List<String> RULE_MARKERS = List.of("지급하지않", "지급되지않", "보장하지않", "감액", "제외", "다만", "한하여", "면책");

    private SectionAnswerCandidates() {}

    /** numbers: 숫자 후보 (비면 숫자형 재료 아님), markers: 조건·예외 표현 (비면 조건·예외 재료 아님) */
    record Candidate(String sentence, List<String> numbers, List<String> markers) {
        Candidate(String sentence, List<String> numbers) {
            this(sentence, numbers, List.of());
        }

        boolean numeric() {
            return !numbers.isEmpty();
        }

        boolean rule() {
            return !markers.isEmpty();
        }
    }

    static List<String> sentences(String segment) {
        var out = new ArrayList<String>();
        var buffer = new StringBuilder();
        for (String line : segment.split("\n")) {
            if (!buffer.isEmpty()) {
                buffer.append(' ');
            }
            buffer.append(line.strip());
            boolean end = SENTENCE_END.matcher(line).matches()
                    || (line.length() <= SHORT_TABLE_LINE
                            && NUMBER_WITH_UNIT.matcher(line).find()
                            && !ENDS_WITH_PARTICLE.matcher(line).matches());
            if (end) {
                out.add(buffer.toString().strip());
                buffer.setLength(0);
            }
        }
        if (!buffer.isEmpty()) {
            out.add(buffer.toString().strip());
        }
        return List.copyOf(out);
    }

    /**
     * @param compactSelected 고른 글 전체(공백 제외) — 숫자가 몇 번 나오는지 셀 범위
     * @param commonNumbers 업계 공통 숫자 (공백 제외 표기, 예: 90일)
     */
    static List<Candidate> extract(String segment, String compactSelected, Set<String> commonNumbers) {
        var out = new ArrayList<Candidate>();
        for (String sentence : sentences(segment)) {
            if (EXCLUDED_KEYWORDS.stream().anyMatch(sentence::contains)) {
                continue;
            }
            var numbers = new LinkedHashSet<String>();
            Matcher m = NUMBER_WITH_UNIT.matcher(sentence);
            while (m.find()) {
                String number = SectionSegments.compact(m.group());
                int count = occurrences(compactSelected, number);
                if (!commonNumbers.contains(number) && count >= 1 && count <= MAX_OCCURRENCES) {
                    numbers.add(number);
                }
            }
            String compact = SectionSegments.compact(sentence);
            var markers = RULE_MARKERS.stream().filter(compact::contains).toList();
            if (!numbers.isEmpty() || !markers.isEmpty()) {
                out.add(new Candidate(sentence, List.copyOf(numbers), markers));
            }
        }
        return List.copyOf(out);
    }

    /**
     * 앞에 숫자가 붙은 경우(예: 11회 안의 1회)나 소수점 뒤(2.5% 안의 5%)는 다른 숫자로 본다. 공백을 뺀 글에서는 문장 끝 마침표 바로 뒤에 숫자가
     * 붙으므로(…입니다.150만원) 마침표만으로는 소수점으로 보지 않는다
     */
    static int occurrences(String compactText, String number) {
        var counter =
                Pattern.compile("(?<!\\d)(?<!\\d[.,])" + Pattern.quote(number)).matcher(compactText);
        int count = 0;
        while (counter.find()) {
            count++;
        }
        return count;
    }

    /** 숫자 뒤의 단위 (예: 150만원 → 만원, 25% → %) */
    static String unit(String number) {
        return SectionSegments.compact(number).replaceFirst("^[\\d,.]+", "");
    }
}
