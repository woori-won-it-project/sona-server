package com.sona.api.experiment.application;

import com.sona.api.document.domain.Clause;
import com.sona.api.persona.engine.SentenceSplitter;
import com.sona.api.revision.application.RevisionChecker;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 전후 비교에서 근거와 떨어진 표 아래 '주)' 블록을 근거에 잇는다 (이슈 #238).
 *
 * <p>표 칸 근거는 표를 그대로 두고 표 아래에 주)만 붙인다. 주)와 근거 줄 사이에 원래 표 줄이 끼면 근거 바로 앞뒤 새 줄만 보는
 * {@link ExperimentComparisonService#revisedRange} 로는 잡히지 않아 "바뀌지 않음"으로 보였다. 그 문항만 순서대로 찾는다.
 *
 * <ol>
 *   <li>수정 제안의 주) 줄이 수정본의 새 주) 블록에 있다 (어느 쪽이든)
 *   <li>근거와 같은 쪽 새 주) 블록에 근거의 급부명이 있다. 블록 머리(주) 뒤 ~ 쌍점)와 같음 &gt; 머리에 포함 &gt; 블록 안에 포함. 급부명 전체가
 *       괄호 앞 이름보다 먼저다 ("암진단비 (대장암제외)" → "암진단비(대장암제외)", 없으면 "암진단비")
 *   <li>그것도 없으면 같은 쪽 새 주) 블록 중 정답 금액(숫자+단위)이 모두 든 것
 * </ol>
 *
 * 한 블록에 여러 급부를 묶어 쓰므로(든든 "주) 검사비: 급여 MRI검사비 …, 급여 CT검사비 …") 1·2단계 블록은 여러 문항이 함께 쓴다. 금액만 맞는
 * 블록은 급부명으로 잡힌 문항이 없을 때 가장 잘 맞는 문항 하나에만 붙인다 (같은 쪽 여러 급부가 같은 금액이면 엉뚱한 문항에 붙어서다).
 */
final class TableNoteLinker {

    private static final String NOTE = "주)";

    /** 비교에서 지우는 글자: 공백, 괄호, 가운뎃점, 쌍점, 쉼표 */
    private static final Pattern IGNORED = Pattern.compile("[\\s()（）\\[\\]·ㆍ・:：,]+");

    /** 급부명 앞 열 이름 ("구분: 입원" 의 "구분:") */
    private static final Pattern COLUMN_LABEL = Pattern.compile("^[^:()\\s]{1,10}:\\s*");

    /** {@link RevisionChecker#numbers} 와 같은 숫자+단위 */
    private static final Pattern NUMBER_UNIT = Pattern.compile("\\d[\\d,.]*\\s?(?:%|일|년|세|회|개월|만원|원|차년도|배)");

    static final int SUGGESTED = 100;
    static final int AMOUNT = 1;

    /**
     * 주)를 찾을 문항 하나.
     *
     * @param anchor 수정본에서 근거 자리(줄 번호). 금액 단계에서 같은 점수면 가까운 문항이 가져간다
     * @param page 근거 쪽. null 이면 쪽으로 찾지 않는다
     * @param suggestedText 수정 제안 글. 그중 주) 줄만 본다
     * @param benefit 근거의 급부명. 빈 글이면 급부명으로 찾지 않는다
     * @param amounts 정답 보기의 숫자+단위 ({@link RevisionChecker#numbers})
     */
    record Target(int anchor, Integer page, String suggestedText, String benefit, Set<String> amounts) {}

    /** 수정본의 새 주) 블록 [start, end] (끝 포함). head 는 '주)' 뒤 첫 쌍점까지(없으면 빈 글), body 는 '주)' 뒤 전부 (비교용) */
    record Block(int start, int end, Integer page, String text, String head, String body) {}

    /** 문항에 붙인 줄과 어떻게 찾았는지 */
    record Linked(List<Integer> lines, String how) {
        static final Linked NONE = new Linked(List.of(), "");
    }

    private TableNoteLinker() {}

    /**
     * @param lines 수정본 문장
     * @param origin 수정본 문장마다 수정 전 문장 번호 (새 문장은 -1)
     * @param pages 수정본 문장마다 쪽. 모르면 null
     * @return 문항마다 붙일 수정본 줄 (targets 순서)
     */
    static List<Linked> link(List<String> lines, int[] origin, List<Integer> pages, List<Target> targets) {
        List<Block> blocks = blocks(lines, origin, pages);
        List<Names> names = targets.stream().map(t -> Names.of(t.benefit())).toList();
        List<String> all =
                names.stream().flatMap(n -> n.variants().stream()).distinct().toList();

        int[][] score = new int[targets.size()][blocks.size()];
        for (int t = 0; t < targets.size(); t++) {
            Target target = targets.get(t);
            List<String> notes = notes(target.suggestedText());
            for (int b = 0; b < blocks.size(); b++) {
                Block block = blocks.get(b);
                if (notes.stream().anyMatch(note -> same(note, block.text()))) {
                    score[t][b] = SUGGESTED;
                } else if (target.page() != null && target.page().equals(block.page())) {
                    score[t][b] = names.get(t).score(block, all);
                }
            }
        }

        List<Linked> out = new ArrayList<>();
        Set<Integer> named = new HashSet<>();
        for (int t = 0; t < targets.size(); t++) {
            int best = 0;
            for (int b = 0; b < blocks.size(); b++) {
                best = Math.max(best, score[t][b]);
            }
            if (best == 0) {
                out.add(Linked.NONE);
                continue;
            }
            Set<Integer> rows = new TreeSet<>();
            for (int b = 0; b < blocks.size(); b++) {
                if (score[t][b] == best) {
                    named.add(b);
                    add(rows, blocks.get(b));
                }
            }
            out.add(new Linked(List.copyOf(rows), how(best)));
        }
        linkByAmount(blocks, targets, out, named);
        return out;
    }

    /** 급부명·제안으로 못 찾은 문항: 같은 쪽 블록 중 정답 금액이 모두 든 것. 블록 하나는 가장 잘 맞는 문항 하나에만 */
    private static void linkByAmount(List<Block> blocks, List<Target> targets, List<Linked> out, Set<Integer> named) {
        record Candidate(int target, int block, int amountAt, int shared, int distance) {}
        List<Candidate> candidates = new ArrayList<>();
        for (int t = 0; t < targets.size(); t++) {
            Target target = targets.get(t);
            if (!out.get(t).lines().isEmpty() || target.amounts().isEmpty() || target.page() == null) {
                continue;
            }
            String name = Names.of(target.benefit()).full();
            for (int b = 0; b < blocks.size(); b++) {
                Block block = blocks.get(b);
                if (!named.contains(b)
                        && target.page().equals(block.page())
                        && RevisionChecker.numbers(block.text()).keySet().containsAll(target.amounts())) {
                    candidates.add(new Candidate(
                            t,
                            b,
                            firstAmount(block.text(), target.amounts()),
                            shared(name, block.body()),
                            Math.abs(block.start() - target.anchor())));
                }
            }
        }
        candidates.sort(Comparator.comparingInt(Candidate::amountAt)
                .thenComparing(Comparator.comparingInt(Candidate::shared).reversed())
                .thenComparingInt(Candidate::distance)
                .thenComparingInt(Candidate::target));
        Set<Integer> used = new HashSet<>();
        for (Candidate c : candidates) {
            if (!used.add(c.block())) {
                continue;
            }
            Set<Integer> rows = new TreeSet<>(out.get(c.target()).lines());
            add(rows, blocks.get(c.block()));
            out.set(c.target(), new Linked(List.copyOf(rows), how(AMOUNT)));
        }
    }

    private static void add(Set<Integer> rows, Block block) {
        for (int j = block.start(); j <= block.end(); j++) {
            rows.add(j);
        }
    }

    /** 급부명 비교에 쓸 이름: 전체(괄호 안 포함)와 괄호 앞 이름 */
    private record Names(String full, String base) {

        static final int FULL = 2;
        static final int BASE = 1;
        static final int HEAD_EQUAL = 3;
        static final int IN_HEAD = 2;
        static final int IN_BODY = 1;

        static Names of(String benefit) {
            String label =
                    benefit == null ? "" : COLUMN_LABEL.matcher(benefit.strip()).replaceFirst("");
            int paren = label.indexOf('(');
            return new Names(norm(label), norm(paren < 0 ? label : label.substring(0, paren)));
        }

        List<String> variants() {
            return full.isEmpty() ? List.of() : full.equals(base) ? List.of(full) : List.of(full, base);
        }

        /** 0 이면 맞지 않음. 전체 이름이 괄호 앞 이름보다, 같은 이름이면 머리와 같음 &gt; 머리에 포함 &gt; 블록 안에 포함 */
        int score(Block block, List<String> all) {
            // 다른 문항의 더 긴 이름("갑상선암진단비")이 이 급부의 괄호 앞 이름("암진단비")을 품으면, 블록에서 긴 이름 자리를 지운 뒤에 찾는다.
            // 긴 이름 안에만 있으면 머리와 정확히 같을 때만 인정되고, 블록에 따로 적혀 있으면 ("급여 창상봉합술치료비 20만원, 급여 창상봉합술치료비(안면부) …") 인정된다.
            // 괄호까지 붙인 이름도 같다 ("갑상선암진단비(대장암제외형…)" 안의 "암진단비(대장암제외)")
            List<String> longer = all.stream()
                    .filter(other -> !other.equals(full) && !other.equals(base))
                    .filter(other -> other.length() > base.length() && other.contains(base))
                    .sorted(Comparator.comparingInt(String::length).reversed())
                    .toList();
            String head = without(block.head(), longer);
            String body = without(block.body(), longer);
            int f = level(full, block.head(), head, body);
            if (f > 0) {
                return FULL * 10 + f;
            }
            int b = full.equals(base) ? 0 : level(base, block.head(), head, body);
            return b > 0 ? BASE * 10 + b : 0;
        }

        private static String without(String text, List<String> names) {
            String rest = text;
            for (String name : names) {
                rest = rest.replace(name, "|");
            }
            return rest;
        }

        /** 이름이 블록 어디에 있나. 머리와 같음은 원래 머리로, 포함은 긴 이름을 지운 머리·본문으로 본다 */
        private static int level(String name, String rawHead, String head, String body) {
            if (name.isEmpty()) {
                return 0;
            }
            if (rawHead.equals(name)) {
                return HEAD_EQUAL;
            }
            if (head.contains(name)) {
                return IN_HEAD;
            }
            return body.contains(name) ? IN_BODY : 0;
        }
    }

    static String how(int score) {
        if (score == SUGGESTED) {
            return "제안 주)";
        }
        if (score == AMOUNT) {
            return "금액";
        }
        String where = switch (score % 10) {
            case Names.HEAD_EQUAL -> "머리=급부명";
            case Names.IN_HEAD -> "머리에 급부명";
            default -> "블록에 급부명";
        };
        return score / 10 == Names.BASE ? where + "(괄호 앞)" : where;
    }

    /** 수정본의 새 주) 블록: 새 줄 중 '주)' 로 시작하는 줄과, 다음 '주)' 줄이나 원래 줄 전까지 이어지는 새 줄 */
    static List<Block> blocks(List<String> lines, int[] origin, List<Integer> pages) {
        List<Block> out = new ArrayList<>();
        for (int j = 0; j < lines.size(); j++) {
            if (origin[j] >= 0 || !isNote(lines.get(j))) {
                continue;
            }
            int end = j;
            while (end + 1 < lines.size() && origin[end + 1] < 0 && !isNote(lines.get(end + 1))) {
                end++;
            }
            String text = String.join(" ", lines.subList(j, end + 1));
            String after = text.strip().substring(NOTE.length());
            int colon = after.indexOf(':');
            String head = colon < 0 ? "" : norm(after.substring(0, colon));
            out.add(new Block(j, end, pageAt(pages, j), text, head, norm(after)));
            j = end;
        }
        return out;
    }

    /**
     * 설명서 문장마다 쪽. 설명서 글은 조항(쪽)을 줄바꿈으로 이은 것이라 조항마다 문장 수를 세어 나눈다. 수가 맞지 않으면 null
     */
    static List<Integer> pagesOf(List<Clause> clauses, int lineCount) {
        List<Integer> out = new ArrayList<>();
        for (Clause c : clauses) {
            int n = SentenceSplitter.split(GuideTextReader.clauseText(c)).size();
            for (int i = 0; i < n; i++) {
                out.add(c.getStartPage());
            }
        }
        return out.size() == lineCount ? out : null;
    }

    static Integer pageAt(List<Integer> pages, int index) {
        return pages == null || index < 0 || index >= pages.size() ? null : pages.get(index);
    }

    /**
     * 주)에서 정답 금액이 처음 나오는 자리. 한 주)에 두 문항의 금액이 다 있으면("입원 70% … 병실료 50%") 앞에 나온 금액이 주)의 주제다
     */
    private static int firstAmount(String text, Set<String> amounts) {
        var m = NUMBER_UNIT.matcher(text);
        for (int at = 0; m.find(); at++) {
            if (amounts.containsAll(RevisionChecker.numbers(m.group()).keySet())) {
                return at;
            }
        }
        return Integer.MAX_VALUE;
    }

    /** 두 글이 함께 가진 가장 긴 이어진 글자 수. 금액이 같은 급부 중 주)가 이름을 더 많이 담은 급부를 고른다 */
    static int shared(String a, String b) {
        int best = 0;
        int[] prev = new int[b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            for (int j = 1; j <= b.length(); j++) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    best = Math.max(best, cur[j]);
                }
            }
            prev = cur;
        }
        return best;
    }

    private static boolean isNote(String line) {
        return line.strip().startsWith(NOTE);
    }

    /** 제안 글의 주) 줄 */
    private static List<String> notes(String suggestedText) {
        if (suggestedText == null) {
            return List.of();
        }
        return suggestedText
                .lines()
                .map(String::strip)
                .filter(line -> line.startsWith(NOTE) && line.length() > NOTE.length())
                .toList();
    }

    /** 제안 주)와 수정본 주) 블록이 같은 글인가: 공백·경고 표시·쌍점 차이는 무시 */
    private static boolean same(String suggested, String revised) {
        return RevisionChecker.appearsIn(colonless(suggested), colonless(revised));
    }

    private static String colonless(String s) {
        return s.replaceAll("[:：]", "");
    }

    static String norm(String s) {
        return s == null ? "" : IGNORED.matcher(s).replaceAll("");
    }
}
