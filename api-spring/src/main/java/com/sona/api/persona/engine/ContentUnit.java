package com.sona.api.persona.engine;

import java.util.ArrayList;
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
 *
 * <p>설명서 글을 알면 {@link #of(String, List, List)} 로 만든다. 문구가 줄을 넘어 이어지면(표 칸, 줄바꿈된 문장) 그 문구가 걸친 줄들을
 * 통째로 {@code lines} 에 넣어, 짧은 문구도 줄을 넘으면 찾는다 (이슈 #135).
 */
public record ContentUnit(
        String key,
        List<String> phrases,
        Set<String> windows,
        Set<String> lines,
        int anchor,
        int anchorEnd,
        boolean anchorAtLineStart,
        boolean anchorAtLineEnd) {

    /** 반복 문구의 급부명("■" 줄)을 몇 줄 위까지 찾을지 */
    static final int HEADING_LOOKBACK = 8;

    /** 이보다 긴 문구(공백 제외)는 겹침으로 찾는다 */
    static final int LONG_PHRASE = 30;
    /** 겹침으로 볼 최소 글자 수 (공백 제외) */
    static final int WINDOW = 15;

    public ContentUnit(String key, List<String> phrases) {
        this(key, phrases, windows(phrases), Set.of(), -1, -1, false, false);
    }

    public ContentUnit {
        phrases = List.copyOf(phrases);
        windows = Set.copyOf(windows);
        lines = Set.copyOf(lines);
    }

    /**
     * 설명서 문장(줄)을 보고 문구를 맞춘다.
     *
     * <ul>
     *   <li>문구가 여러 개면 먼저 공백으로 이어 붙인 문구를 찾는다. 예전에는 줄바꿈이 든 발췌를 줄마다 나눠 저장해 "습니다." 같은 조각이 엉뚱한
     *       줄을 근거로 잡았다. 이어 붙인 문구가 설명서에 있으면 그것만 쓴다
     *   <li>문구가 한 줄 안에 있으면 그대로, 여러 줄에 걸치면 걸친 줄들을 {@code lines} 로
     *   <li>설명서에서 못 찾은 문구는 그대로 둔다 (긴 문구 겹침 찾기)
     * </ul>
     *
     * 걸친 줄 중 설명서에 두 번 이상 나오는 줄(표 머리, "지급되지 않습니다." 같은 반복 문장)은 다른 곳을 근거로 잡지 않게 빼고, 모두 반복 줄이면 다
     * 넣는다. {@link #anchor()}·{@link #anchorEnd()} 는 처음 찾은 문구가 시작·끝나는 문장 번호(못 찾으면 -1)로, 리포트·수정 제안은 이 자리를 근거로 쓴다.
     * 문구가 줄 처음에서 시작하거나 줄 끝에서 끝나면 그쪽으로는 문장을 더 잇지 않는다 (표 옆 칸이 붙지 않게).
     */
    public static ContentUnit of(String key, List<String> phrases, List<String> sentences) {
        return of(key, phrases, sentences, null);
    }

    /**
     * {@link #of(String, List, List)} 와 같되, 문구가 설명서 여러 곳에 똑같이 나오면 {@code hint}(문항 질문)로 자리를 고른다 (이슈 #218).
     * 표에서 "특약 보험가입금액의 20% (다만, …10%를지급함)" 처럼 같은 칸 글이 여러 급부에 반복되면 처음 것만 잡아 엉뚱한 급부를 근거로 삼았다.
     * 각 자리 바로 위의 "■" 줄(급부명)이 질문과 가장 많이 겹치는 자리를 고르고, 같으면 앞 자리. hint 가 없으면 처음 자리
     */
    public static ContentUnit of(String key, List<String> phrases, List<String> sentences, String hint) {
        List<String> given =
                phrases.stream().filter(p -> p != null && !p.isBlank()).toList();
        var text = new GuideIndex(sentences, hint);
        if (given.size() > 1) {
            String joined = String.join(" ", given);
            var span = text.find(joined);
            if (span != null) {
                return unit(key, List.of(joined), text, List.of(span));
            }
        }
        var spans = new ArrayList<int[]>();
        for (String phrase : given) {
            var span = text.find(phrase);
            if (span != null) {
                spans.add(span);
            }
        }
        return unit(key, given, text, spans);
    }

    private static ContentUnit unit(String key, List<String> phrases, GuideIndex text, List<int[]> spans) {
        var lines = new HashSet<String>();
        for (int[] span : spans) {
            if (span[0] == span[1]) {
                continue;
            }
            var unique = new HashSet<String>();
            var all = new HashSet<String>();
            for (int i = span[0]; i <= span[1]; i++) {
                String line = text.compact.get(i);
                if (line.isEmpty()) {
                    continue;
                }
                all.add(line);
                if (text.count(line) == 1) {
                    unique.add(line);
                }
            }
            lines.addAll(unique.isEmpty() ? all : unique);
        }
        int anchor = spans.isEmpty() ? -1 : spans.getFirst()[0];
        int anchorEnd = spans.isEmpty() ? -1 : spans.getFirst()[1];
        boolean atStart = !spans.isEmpty() && spans.getFirst()[2] == 1;
        boolean atEnd = !spans.isEmpty() && spans.getFirst()[3] == 1;
        return new ContentUnit(key, phrases, windows(phrases), lines, anchor, anchorEnd, atStart, atEnd);
    }

    public boolean appearsIn(String sentence) {
        String s = sentence.replace(" ", "");
        boolean whole = phrases.stream()
                .map(p -> p.replace(" ", ""))
                .filter(p -> !p.isEmpty())
                .anyMatch(s::contains);
        if (whole) {
            return true;
        }
        String compact = compact(sentence);
        if (!lines.isEmpty() && lines.contains(compact)) {
            return true;
        }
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

    /** 공백을 뺀 줄들을 이어 붙인 글. 문구가 처음 나오는 곳의 시작·끝 줄 번호를 찾는다 */
    private static final class GuideIndex {
        private final List<String> compact = new ArrayList<>();
        private final StringBuilder whole = new StringBuilder();
        private final List<Integer> ends = new ArrayList<>();
        private final java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        private final Set<String> hintPairs;

        private GuideIndex(List<String> sentences, String hint) {
            this.hintPairs = hint == null ? Set.of() : pairs(ContentUnit.compact(hint));
            for (String sentence : sentences) {
                String c = ContentUnit.compact(sentence);
                compact.add(c);
                whole.append(c);
                ends.add(whole.length());
                counts.merge(c, 1, Integer::sum);
            }
        }

        private int count(String line) {
            return counts.getOrDefault(line, 0);
        }

        /** @return {시작 줄, 끝 줄, 줄 처음에서 시작하면 1, 줄 끝에서 끝나면 1}. 없으면 null */
        private int[] find(String phrase) {
            String target = ContentUnit.compact(phrase);
            if (target.isEmpty()) {
                return null;
            }
            int at = whole.indexOf(target);
            if (at < 0) {
                return null;
            }
            if (!hintPairs.isEmpty()) {
                int best = heading(lineAt(at));
                for (int next = whole.indexOf(target, at + 1); next >= 0; next = whole.indexOf(target, next + 1)) {
                    int score = heading(lineAt(next));
                    if (score > best) {
                        best = score;
                        at = next;
                    }
                }
            }
            int first = lineAt(at);
            int last = lineAt(at + target.length() - 1);
            int firstStart = ends.get(first) - compact.get(first).length();
            return new int[] {first, last, at == firstStart ? 1 : 0, at + target.length() == ends.get(last) ? 1 : 0};
        }

        /** 이 줄 바로 위(또는 이 줄)의 "■" 줄이 질문과 겹치는 글자 2개 묶음 수. 다른 "■" 줄을 만나기 전까지만 본다 */
        private int heading(int line) {
            for (int i = line; i >= 0 && line - i <= HEADING_LOOKBACK; i--) {
                String c = compact.get(i);
                if (c.startsWith("■")) {
                    int score = 0;
                    for (String pair : pairs(c)) {
                        if (hintPairs.contains(pair)) {
                            score++;
                        }
                    }
                    return score;
                }
            }
            return 0;
        }

        private static Set<String> pairs(String text) {
            var out = new HashSet<String>();
            for (int i = 0; i + 2 <= text.length(); i++) {
                out.add(text.substring(i, i + 2));
            }
            return out;
        }

        private int lineAt(int offset) {
            for (int i = 0; i < ends.size(); i++) {
                if (offset < ends.get(i)) {
                    return i;
                }
            }
            return ends.size() - 1;
        }
    }
}
