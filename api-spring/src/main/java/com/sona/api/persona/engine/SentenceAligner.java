package com.sona.api.persona.engine;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 재실험 설명서 문장이 첫 실험 설명서의 어느 문장을 고친 것인지 찾는다.
 * 같은 사람은 같은 문장 앞에서 같은 '귀찮음'(읽기 제비)을 가져야, 수정으로 읽을 확률이 오를 때 읽는 사람이 늘기만 한다.
 *
 * <ol>
 *   <li>글자가 똑같은 문장은 순서를 지키며 짝을 짓는다 (최장 공통 부분열)
 *   <li>짝 사이에 남은 새 문장은 같은 구간의 원래 문장 중 가장 비슷한 것(글자 2개 묶음 겹침 {@value #MIN_SIMILARITY} 이상)을
 *       고친 것으로 본다. 한 문장을 둘로 나눴으면 둘 다 같은 원래 문장을 가리킨다
 *   <li>⚠ 로 시작하는 경고 줄과 비슷한 원래 문장이 없는 문장은 새로 생긴 문장(-1)이다
 * </ol>
 */
public final class SentenceAligner {

    static final double MIN_SIMILARITY = 0.5;

    private SentenceAligner() {}

    /** @return 새 문장마다 원래 문장 위치. 새로 생긴 문장은 -1 */
    public static int[] align(List<String> before, List<String> after) {
        int n = before.size();
        int m = after.size();
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lcs[i][j] = before.get(i).equals(after.get(j))
                        ? lcs[i + 1][j + 1] + 1
                        : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        int[] origin = new int[m];
        Arrays.fill(origin, -1);
        int i = 0;
        int j = 0;
        int gapBefore = 0;
        int gapAfter = 0;
        while (i < n && j < m) {
            if (before.get(i).equals(after.get(j))) {
                matchGap(before, after, gapBefore, i, gapAfter, j, origin);
                origin[j] = i;
                i++;
                j++;
                gapBefore = i;
                gapAfter = j;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        matchGap(before, after, gapBefore, n, gapAfter, m, origin);
        return origin;
    }

    /** 짝 사이 구간: 새 문장마다 같은 구간의 가장 비슷한 원래 문장을 찾는다 */
    private static void matchGap(
            List<String> before, List<String> after, int b0, int b1, int a0, int a1, int[] origin) {
        for (int j = a0; j < a1; j++) {
            String s = after.get(j);
            if (s.stripLeading().startsWith("⚠")) {
                continue;
            }
            double best = MIN_SIMILARITY;
            for (int i = b0; i < b1; i++) {
                double sim = similarity(before.get(i), s);
                if (sim >= best) {
                    best = sim;
                    origin[j] = i;
                }
            }
        }
    }

    /** 글자 2개 묶음 겹침 (작은 쪽 기준). 문장을 둘로 나눠도 나뉜 조각이 원래 문장과 높게 나온다 */
    static double similarity(String a, String b) {
        Set<String> x = bigrams(a);
        Set<String> y = bigrams(b);
        if (x.isEmpty() || y.isEmpty()) {
            return 0.0;
        }
        Set<String> common = new HashSet<>(x);
        common.retainAll(y);
        return (double) common.size() / Math.min(x.size(), y.size());
    }

    private static Set<String> bigrams(String s) {
        String t = s.replaceAll("\\s+", "");
        Set<String> out = new HashSet<>();
        for (int k = 0; k + 2 <= t.length(); k++) {
            out.add(t.substring(k, k + 2));
        }
        return out;
    }
}
