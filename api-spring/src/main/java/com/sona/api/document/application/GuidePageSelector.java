package com.sona.api.document.application;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * 페르소나가 읽을 상품설명서 쪽 고르기 (이슈 #90).
 *
 * <p>문항은 설명서 전체를 보고 만들기 때문에, 문항 근거가 있는 쪽은 반드시 넣는다. 전체를 읽히면 메모가 앞에서부터 차서
 * 뒷부분 근거를 아무도 기억하지 못하므로(파일럿 EVIDENCE 8-21), 남은 분량은 근거 쪽에 가까운 쪽부터 채우고 분량에서 멈춘다.
 */
public final class GuidePageSelector {

    private GuidePageSelector() {}

    /**
     * @param pages 쪽별 글 (0번 = 1쪽)
     * @param evidencePages 반드시 넣을 쪽 번호 (1부터). 범위 밖·빈 쪽은 무시한다
     * @param budget 전체 글자 수 한도. 근거 쪽만으로 넘으면 근거 쪽만 쓴다
     * @return 고른 쪽 번호, 원래 순서
     */
    public static List<Integer> select(List<String> pages, Collection<Integer> evidencePages, int budget) {
        int n = pages.size();
        var chosen = new TreeSet<Integer>();
        int total = 0;
        for (Integer page : evidencePages) {
            if (page != null && usable(pages, page) && chosen.add(page)) {
                total += length(pages, page);
            }
        }
        var anchors = new ArrayList<>(chosen);
        if (anchors.isEmpty()) {
            // 근거 쪽이 없으면 앞에서부터 읽는다
            for (int page = 1; page <= n && total < budget; page++) {
                if (usable(pages, page) && total + length(pages, page) <= budget) {
                    chosen.add(page);
                    total += length(pages, page);
                }
            }
            return List.copyOf(chosen);
        }
        // 근거 쪽에서 가까운 쪽부터 (거리 1 → 2 → ...), 들어가는 쪽만 넣는다
        for (int distance = 1; distance < n && total < budget; distance++) {
            for (int anchor : anchors) {
                for (int page : new int[] {anchor - distance, anchor + distance}) {
                    if (usable(pages, page) && !chosen.contains(page) && total + length(pages, page) <= budget) {
                        chosen.add(page);
                        total += length(pages, page);
                    }
                }
            }
        }
        return List.copyOf(chosen);
    }

    private static boolean usable(List<String> pages, int page) {
        return page >= 1 && page <= pages.size() && !pages.get(page - 1).isBlank();
    }

    private static int length(List<String> pages, int page) {
        return pages.get(page - 1).length();
    }
}
