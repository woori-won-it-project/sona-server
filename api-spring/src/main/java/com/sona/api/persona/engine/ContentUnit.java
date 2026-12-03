package com.sona.api.persona.engine;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 내용 묶음: 질문 하나의 정답을 담은 설명서 문구들. 같은 내용이 여러 곳에 반복돼도 사람마다 '한 번만' 볼지 정하고,
 * 놓치면 그 문구가 나오는 문장을 모두 가린다 (파일럿 C안 v4).
 *
 * <p>문구가 짧으면(파일럿 4~20자) 문장 안에 문구가 통째로 있어야 한다. section 방식은 근거 문장 전체(여러 줄)를 문구로 저장하는데, 설명서 글의
 * "문장"은 PDF 한 줄이라 통째로는 절대 들어가지 않는다. 그래서 {@value #LONG_PHRASE}자를 넘는 문구는 문장과 {@value #WINDOW}자 이상
 * 겹치면 나온 것으로 본다 (이슈 #129). 겹침 조각은 처음 한 번 만들어 둔다 (페르소나 81명 × 문장 수천 개를 빠르게).
 */
public record ContentUnit(String key, List<String> phrases, Set<String> windows) {

    /** 이보다 긴 문구(공백 제외)는 겹침으로 찾는다 */
    static final int LONG_PHRASE = 30;
    /** 겹침으로 볼 최소 글자 수 (공백 제외) */
    static final int WINDOW = 15;

    public ContentUnit(String key, List<String> phrases) {
        this(key, phrases, windows(phrases));
    }

    public ContentUnit {
        phrases = List.copyOf(phrases);
        windows = Set.copyOf(windows);
    }

    public boolean appearsIn(String sentence) {
        String s = sentence.replace(" ", "");
        boolean whole = phrases.stream()
                .map(p -> p.replace(" ", ""))
                .filter(p -> !p.isEmpty())
                .anyMatch(s::contains);
        if (whole || windows.isEmpty()) {
            return whole;
        }
        String compact = compact(sentence);
        for (int i = 0; i + WINDOW <= compact.length(); i++) {
            if (windows.contains(compact.substring(i, i + WINDOW))) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> windows(List<String> phrases) {
        var out = new HashSet<String>();
        for (String phrase : phrases) {
            String p = compact(phrase);
            if (p.length() <= LONG_PHRASE) {
                continue;
            }
            for (int i = 0; i + WINDOW <= p.length(); i++) {
                out.add(p.substring(i, i + WINDOW));
            }
        }
        return out;
    }

    private static String compact(String text) {
        return text.replaceAll("\\s+", "");
    }
}
