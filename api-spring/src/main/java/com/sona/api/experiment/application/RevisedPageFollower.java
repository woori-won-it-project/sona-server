package com.sona.api.experiment.application;

import com.sona.api.persona.engine.SentenceAligner;
import com.sona.api.persona.engine.SentenceSplitter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 수정본에서 이전 버전이 읽은 글이 어디로 옮겨 갔는지 찾아, 그 글을 쪽별로 돌려준다 (이슈 #213).
 *
 * <p>수정하면서 글이 다음 쪽으로 밀리면(검수 115 Q4: 44쪽 끝 → 45쪽 첫머리) 같은 쪽 번호를 읽어서는 고친 글을 못 본다.
 *
 * <ul>
 *   <li>이전 버전 글과 수정본 전체를 문장 단위로 맞춘다 ({@link SentenceAligner}, 재실험 읽기와 같은 맞춤)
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
        int[] origin = SentenceAligner.align(before, after);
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

    private static String compact(String line) {
        return line.replaceAll("(?U)\\s+", "");
    }
}
