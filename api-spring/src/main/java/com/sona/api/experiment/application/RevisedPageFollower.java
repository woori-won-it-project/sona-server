package com.sona.api.experiment.application;

import com.sona.api.persona.engine.SentenceSplitter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 수정본에서 이전 버전이 읽은 글이 어디로 옮겨 갔는지 찾아, 그 글을 쪽별로 돌려준다 (이슈 #213).
 *
 * <p>수정하면서 글이 다음 쪽으로 밀리면(검수 115 Q4: 44쪽 끝 → 45쪽 첫머리) 같은 쪽 번호를 읽어서는 고친 글을 못 본다.
 *
 * <ul>
 *   <li>이전 버전 글과 수정본 전체를 문장 단위로 맞춘다 ({@link #align}). 고친 줄도 그 자리에서 짝으로 친다
 *   <li>이전 글과 짝이 된 문장(그대로 둔 것, 고친 것)을 읽는다
 *   <li>짝이 된 두 문장 사이에 새로 들어온 문장도 읽는다. 단 두 문장이 이전 버전에서 같은 쪽이나 붙은 쪽이었고,
 *       새 문장이 두 문장 중 한쪽과 같은 쪽에 있고, 지워진 문장 수 + {@value #MAX_INSERTED_LINES}줄까지만.
 *       이전 버전이 따로 읽은 두 쪽 사이의 글(검수 115 45쪽의 다른 특약 글 등)을 더 읽히지 않으려는 것이다
 *   <li>글자가 똑같은 문장이 하나도 없으면 빈 목록. 부르는 쪽이 예전처럼 같은 쪽 번호를 읽는다
 * </ul>
 */
final class RevisedPageFollower {

    /** 짝이 된 두 문장 사이에 새로 들어온 문장을 몇 줄까지 함께 읽을지 */
    static final int MAX_INSERTED_LINES = 15;

    /** 맞춤 점수: 글자가 똑같은 줄 */
    private static final int SAME = 10;

    /** 맞춤 점수: 고친 줄 ({@link #weight}) */
    private static final int EDITED = 9;

    /** 맞춤이 끊겼다 다시 이어질 때마다 빼는 점수 */
    private static final int JUMP = 2;

    static final double EDITED_SIMILARITY = 0.8;

    /** 한 줄이 다른 줄을 품을 때 고친 줄로 보는 가장 짧은 글자 수 (띄어쓰기 빼고) */
    static final int MIN_CONTAINED_CHARS = 10;

    private static final int NONE = Integer.MIN_VALUE / 4;

    record Part(int page, String content) {}

    private RevisedPageFollower() {}

    /** @param previous 이전 버전이 읽은 글 (쪽 번호, 글) 읽은 순서대로 */
    static List<Part> follow(List<Part> previous, List<String> pages) {
        List<String> before = new ArrayList<>();
        List<Integer> beforePage = new ArrayList<>();
        for (Part part : previous) {
            if (part.content() == null) {
                continue;
            }
            for (String line : SentenceSplitter.split(part.content())) {
                before.add(line);
                beforePage.add(part.page());
            }
        }
        List<String> after = new ArrayList<>();
        List<Integer> pageOf = new ArrayList<>();
        for (int page = 1; page <= pages.size(); page++) {
            for (String line : SentenceSplitter.split(pages.get(page - 1))) {
                after.add(line);
                pageOf.add(page);
            }
        }
        if (before.isEmpty() || after.isEmpty()) {
            return List.of();
        }
        int[] origin = align(before, after);
        boolean anchored = false;
        for (int j = 0; j < origin.length && !anchored; j++) {
            anchored = origin[j] >= 0 && compact(after.get(j)).equals(compact(before.get(origin[j])));
        }
        if (!anchored) {
            return List.of();
        }

        boolean[] keep = new boolean[after.size()];
        int last = -1;
        for (int j = 0; j < origin.length; j++) {
            if (origin[j] < 0) {
                continue;
            }
            keep[j] = true;
            boolean sameRun = last >= 0 && beforePage.get(origin[j]) - beforePage.get(origin[last]) <= 1;
            if (sameRun && j - last > 1) {
                int deleted = Math.max(0, origin[j] - origin[last] - 1);
                if (j - last - 1 <= deleted + MAX_INSERTED_LINES) {
                    for (int k = last + 1; k < j; k++) {
                        int page = pageOf.get(k);
                        keep[k] = page == pageOf.get(last) || page == pageOf.get(j);
                    }
                }
            }
            last = j;
        }

        Map<Integer, List<String>> kept = new LinkedHashMap<>();
        Map<Integer, Integer> total = new LinkedHashMap<>();
        for (int j = 0; j < after.size(); j++) {
            total.merge(pageOf.get(j), 1, Integer::sum);
            if (keep[j]) {
                kept.computeIfAbsent(pageOf.get(j), p -> new ArrayList<>()).add(after.get(j));
            }
        }
        List<Part> parts = new ArrayList<>();
        kept.forEach((page, lines) -> parts.add(new Part(
                page,
                // 쪽 전체를 읽으면 쪽 글을 그대로 둔다 (표 줄 모양 등을 지키려고)
                lines.size() == total.get(page) ? pages.get(page - 1) : String.join("\n", lines))));
        return parts;
    }

    /**
     * 이전 글 줄마다 수정본의 어느 줄과 짝인지 찾는다 (이슈 #242). 새 줄마다 이전 줄 위치, 짝이 없으면 -1.
     *
     * <p>똑같은 줄만 세는 최장 공통 부분열은 상품요약서처럼 같은 표가 여러 쪽에 반복되면 틀린다. 담당자가 한 표의 칸에 주)를 붙이면 그 줄은
     * 글자가 달라지고, 공통 부분열은 줄 하나라도 더 맞추려고 그 표 중간에서 다른 쪽의 그대로인 복사본으로 건너뛴다 (검수 115 V5 Q6: 20쪽
     * 주)가 빠지고 21쪽 L2 표를 읽음). 그래서
     *
     * <ul>
     *   <li>똑같은 줄 {@value #SAME}점, 고친 줄(비슷한 줄) {@value #EDITED}점
     *   <li>맞춤이 끊겼다가 다시 이어질 때마다 {@value #JUMP}점을 뺀다. 건너뛴 줄 수와는 상관없다 (읽은 두 쪽 사이가 멀어도 같다)
     * </ul>
     *
     * 고친 줄을 그 자리에서 이어 맞추면(9점) 다른 복사본으로 건너뛰어 똑같은 줄 하나를 더 맞추는 것(10 - 2점)보다 높다.
     */
    static int[] align(List<String> before, List<String> after) {
        int n = before.size();
        int m = after.size();
        List<Set<String>> beforePairs =
                before.stream().map(RevisedPageFollower::pairs).toList();
        List<Set<String>> afterPairs =
                after.stream().map(RevisedPageFollower::pairs).toList();
        // run: 마지막 걸음이 짝 짓기. gap: 마지막 걸음이 줄 건너뛰기 (처음 상태 포함)
        int[][] run = new int[n + 1][m + 1];
        int[][] gap = new int[n + 1][m + 1];
        for (int[] row : run) {
            Arrays.fill(row, NONE);
        }
        for (int i = 0; i <= n; i++) {
            for (int j = 0; j <= m; j++) {
                if (i > 0 && j > 0) {
                    int w = weight(before.get(i - 1), after.get(j - 1), beforePairs.get(i - 1), afterPairs.get(j - 1));
                    if (w > 0) {
                        run[i][j] = w + Math.max(run[i - 1][j - 1], gap[i - 1][j - 1] - JUMP);
                    }
                }
                if (i == 0 && j == 0) {
                    gap[i][j] = 0;
                    continue;
                }
                int best = NONE;
                if (i > 0) {
                    best = Math.max(best, Math.max(run[i - 1][j], gap[i - 1][j]));
                }
                if (j > 0) {
                    best = Math.max(best, Math.max(run[i][j - 1], gap[i][j - 1]));
                }
                gap[i][j] = best;
            }
        }
        int[] origin = new int[m];
        Arrays.fill(origin, -1);
        int i = n;
        int j = m;
        boolean inRun = run[n][m] >= gap[n][m];
        while (i > 0 && j > 0) {
            if (inRun) {
                origin[j - 1] = i - 1;
                int w = weight(before.get(i - 1), after.get(j - 1), beforePairs.get(i - 1), afterPairs.get(j - 1));
                inRun = run[i][j] == w + run[i - 1][j - 1];
                i--;
                j--;
            } else if (run[i - 1][j] == gap[i][j]) {
                i--;
                inRun = true;
            } else if (gap[i - 1][j] == gap[i][j]) {
                i--;
            } else if (run[i][j - 1] == gap[i][j]) {
                j--;
                inRun = true;
            } else {
                j--;
            }
        }
        return origin;
    }

    /**
     * 똑같은 줄 {@value #SAME}점, 고친 줄 {@value #EDITED}점, 아니면 0. 고친 줄은 한 줄이 다른 줄을 통째로 품거나(주)를 덧붙임 등, 짧은
     * 줄은 {@value #MIN_CONTAINED_CHARS}자 이상) 글자 2개 묶음이 두 줄 합 기준 {@value #EDITED_SIMILARITY} 이상 겹치는 줄이다. 한쪽만
     * 기준으로 재면 "입원은 120일까지"와 "다른 특약의 입원은 180일까지"가 고친 줄로 잡힌다
     */
    private static int weight(String before, String after, Set<String> beforePairs, Set<String> afterPairs) {
        if (before.equals(after)) {
            return SAME;
        }
        String b = compact(before);
        String a = compact(after);
        String shorter = b.length() <= a.length() ? b : a;
        if (shorter.length() >= MIN_CONTAINED_CHARS && (a.contains(b) || b.contains(a))) {
            return EDITED;
        }
        if (beforePairs.isEmpty() || afterPairs.isEmpty()) {
            return 0;
        }
        int common = 0;
        for (String pair : beforePairs) {
            if (afterPairs.contains(pair)) {
                common++;
            }
        }
        return 2.0 * common >= EDITED_SIMILARITY * (beforePairs.size() + afterPairs.size()) ? EDITED : 0;
    }

    /** 글자 2개 묶음 (띄어쓰기 무시) */
    private static Set<String> pairs(String line) {
        String t = compact(line);
        Set<String> out = new HashSet<>();
        for (int k = 0; k + 2 <= t.length(); k++) {
            out.add(t.substring(k, k + 2));
        }
        return out;
    }

    private static String compact(String line) {
        return line.replaceAll("(?U)\\s+", "");
    }
}
