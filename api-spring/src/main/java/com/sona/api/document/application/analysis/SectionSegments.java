package com.sona.api.document.application.analysis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * section 방식 특약 구간 나누기 (이슈 #84). 특약 글을 머리 줄과 번호 주석 줄({@code 1. … 2. …})에서 나누고, 80자(공백 제외) 이하 조각은 앞
 * 구간에 붙인다. 여러 특약에 똑같이 나오는 구간(공통 문구)은 판례 검색에서 뺀다.
 */
final class SectionSegments {
    static final int SHORT_SEGMENT_CHARS = 80;
    static final int COMMON_MIN_RIDERS = 3;
    private static final Pattern NUMBERED_NOTE = Pattern.compile("^\\d{1,2}\\s*\\.\\s*\\S.*");
    private static final Pattern LEADING_NOTE_NUMBER = Pattern.compile("^\\s*\\d{1,2}\\s*\\.");

    private SectionSegments() {}

    /**
     * 질문 생성(3-2)용 구간 머리 줄: {@code Q :}, {@code ■}/{@code ◼}(문서에는 U+25FC 로 들어 있음), {@code -. 무배당…}, 번호 주석
     * {@code 1.}
     */
    private static final Pattern GENERATION_HEAD =
            Pattern.compile("^(Q\\s*:|[■◼]|-\\s*\\.\\s*무배당|\\d{1,2}\\s*\\.\\s*\\S).*");

    /** riderText: 머리 줄을 포함한 특약 블록 글 (줄바꿈으로 나뉜 정리된 줄) */
    static List<String> split(String riderText) {
        return split(riderText, NUMBERED_NOTE);
    }

    /** 고른 블록 하나를 질문 생성 구간으로 나눈다 (블록 경계를 넘지 않는다) */
    static List<String> splitForGeneration(String blockText) {
        return split(blockText, GENERATION_HEAD);
    }

    private static List<String> split(String source, Pattern head) {
        var raw = new ArrayList<StringBuilder>();
        for (String line : source.split("\n")) {
            if (raw.isEmpty() || head.matcher(line).matches()) {
                raw.add(new StringBuilder(line));
            } else {
                raw.getLast().append('\n').append(line);
            }
        }
        var merged = new ArrayList<String>();
        for (var piece : raw) {
            String text = piece.toString();
            if (!merged.isEmpty() && compact(text).length() <= SHORT_SEGMENT_CHARS) {
                merged.set(merged.size() - 1, merged.getLast() + "\n" + text);
            } else {
                merged.add(text);
            }
        }
        return List.copyOf(merged);
    }

    /**
     * COMMON_MIN_RIDERS 개 이상 특약에 똑같이 나오는 구간의 비교 키({@link #commonKey}). 같은 주석이 특약마다 다른 번호(1. / 2.)로 붙어 있어
     * 맨 앞 번호와 공백은 빼고 비교한다.
     */
    static Set<String> common(List<List<String>> segmentsByRider) {
        Map<String, Integer> riders = new HashMap<>();
        for (var segments : segmentsByRider) {
            Set<String> seen = new HashSet<>();
            for (String segment : segments) {
                if (seen.add(commonKey(segment))) {
                    riders.merge(commonKey(segment), 1, Integer::sum);
                }
            }
        }
        var common = new HashSet<String>();
        riders.forEach((text, count) -> {
            if (count >= COMMON_MIN_RIDERS) {
                common.add(text);
            }
        });
        return Set.copyOf(common);
    }

    /** 공통 문구 비교 키: 맨 앞 주석 번호(예: "2.")를 빼고 공백을 모두 뺀 글 */
    static String commonKey(String segment) {
        return compact(LEADING_NOTE_NUMBER.matcher(segment).replaceFirst(""));
    }

    static String compact(String text) {
        var sb = new StringBuilder(text.length());
        text.codePoints().filter(c -> !Character.isWhitespace(c)).forEach(sb::appendCodePoint);
        return sb.toString();
    }
}
