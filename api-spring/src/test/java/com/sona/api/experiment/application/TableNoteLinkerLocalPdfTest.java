package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.document.application.GuidePdfText;
import com.sona.api.persona.engine.SentenceAligner;
import com.sona.api.persona.engine.SentenceSplitter;
import com.sona.api.revision.application.RevisionChecker;
import com.sona.api.revision.application.RevisionSuggestionService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 실제 상품요약서 원본과 재실험용(표 아래 주) 추가본)으로 주) 연결을 확인한다 (이슈 #238). 파일은 저장소에 넣지 않는다.
 *
 * <p>SONA_GUIDE_PAIRS_DIR 폴더에서 "이름.pdf" 와 "이름_재실험용.pdf"(끝말은 SONA_GUIDE_REVISED_SUFFIX) 짝을 찾는다. 근거는 새 주)가 생긴 쪽의 표 급부("■" 줄)마다 그 아래 첫
 * 숫자 줄로 삼고(수정 제안 없이 2단계만), 쪽마다 "근거 급부 → 연결된 주)" 를 출력한다.
 */
@EnabledIfEnvironmentVariable(named = "SONA_GUIDE_PAIRS_DIR", matches = ".+")
class TableNoteLinkerLocalPdfTest {

    /** 수정본 파일 이름 끝. SONA_GUIDE_REVISED_SUFFIX 로 바꾼다 (예: "_마스터") */
    private static final String REVISED_SUFFIX =
            System.getenv().getOrDefault("SONA_GUIDE_REVISED_SUFFIX", "_재실험용") + ".pdf";

    @Test
    void linksNotesUnderTablesInRealGuides() throws Exception {
        Path dir = Path.of(System.getenv("SONA_GUIDE_PAIRS_DIR"));
        List<Path> revisedFiles;
        try (Stream<Path> files = Files.list(dir)) {
            revisedFiles = files.filter(p -> p.getFileName().toString().endsWith(REVISED_SUFFIX))
                    .sorted()
                    .toList();
        }
        assertThat(revisedFiles).isNotEmpty();
        for (Path revisedFile : revisedFiles) {
            String name = revisedFile.getFileName().toString();
            Path originalFile = revisedFile.resolveSibling(name.replace(REVISED_SUFFIX, ".pdf"));
            if (Files.isRegularFile(originalFile)) {
                report(originalFile, revisedFile);
            }
        }
    }

    private static void report(Path originalFile, Path revisedFile) throws Exception {
        Lines before = lines(GuidePdfText.pages(Files.readAllBytes(originalFile)));
        Lines after = lines(GuidePdfText.pages(Files.readAllBytes(revisedFile)));
        int[] origin = SentenceAligner.align(before.text(), after.text());
        List<TableNoteLinker.Block> blocks = TableNoteLinker.blocks(after.text(), origin, after.page());

        System.out.println("\n=== " + originalFile.getFileName() + " → " + revisedFile.getFileName());
        System.out.println("새 주) " + blocks.size() + "개");
        for (int j = 0; j < origin.length; j++) {
            String line = after.text().get(j).strip();
            if (line.startsWith("주)")
                    && origin[j] >= 0
                    && !before.text().get(origin[j]).strip().startsWith("주)")) {
                System.out.println("  (원래 줄을 고친 것으로 맞춰진 주) " + cut(line, 60) + " ← "
                        + cut(before.text().get(origin[j]), 40) + ")");
            }
        }
        Set<Integer> pages = new java.util.TreeSet<>();
        blocks.forEach(b -> pages.add(b.page()));
        int linkedTotal = 0;
        for (int page : pages) {
            List<TableNoteLinker.Target> targets = new ArrayList<>();
            List<String> labels = new ArrayList<>();
            for (int j = 0; j < after.text().size(); j++) {
                // 수정본 쪽의 원래 표 급부 줄 ("■ …") 아래 금액 줄을 근거로. 정답은 그 줄의 첫 금액(원·%)
                if (after.page().get(j) != page || origin[j] < 0) {
                    continue;
                }
                int i = origin[j];
                String line = before.text().get(i).strip();
                if (!line.startsWith("■")) {
                    continue;
                }
                int evidence = amountLine(before.text(), i + 1);
                if (evidence < 0) {
                    continue;
                }
                String text = before.text().get(evidence);
                String benefit = RevisionSuggestionService.benefit(before.text(), evidence, text);
                Set<String> amounts = RevisionChecker.numbers(text).keySet().stream()
                        .filter(n -> MONEY.matcher(n).find())
                        .limit(1)
                        .collect(java.util.stream.Collectors.toSet());
                int anchor = indexOf(origin, evidence, j);
                targets.add(new TableNoteLinker.Target(anchor, page, null, benefit, amounts));
                labels.add(benefit.isEmpty() ? "(급부명 없음) " + cut(text, 30) : benefit);
            }
            List<TableNoteLinker.Linked> linked = TableNoteLinker.link(after.text(), origin, after.page(), targets);
            System.out.println("\n[" + page + "쪽] 근거 " + targets.size() + "개");
            System.out.println("| 근거 급부 | 정답 금액 | 찾은 방법 | 연결된 주) 블록 |");
            System.out.println("|---|---|---|---|");
            Set<Integer> used = new HashSet<>();
            for (int t = 0; t < targets.size(); t++) {
                List<Integer> rows = linked.get(t).lines();
                used.addAll(rows);
                String note = rows.isEmpty()
                        ? "-"
                        : String.join(" ", rows.stream().map(after.text()::get).toList());
                System.out.println("| " + labels.get(t) + " | " + targets.get(t).amounts() + " | "
                        + (rows.isEmpty() ? "-" : linked.get(t).how()) + " | " + cut(note, 110) + " |");
                if (!rows.isEmpty()) {
                    linkedTotal++;
                }
            }
            blocks.stream()
                    .filter(b -> b.page() == page)
                    .filter(b -> !used.contains(b.start()))
                    .forEach(b -> System.out.println("  (어느 근거에도 안 붙은 주) " + cut(b.text(), 90) + ")"));
        }
        System.out.println("주)가 붙은 근거 " + linkedTotal + "개");
    }

    private record Lines(List<String> text, List<Integer> page) {}

    private static Lines lines(List<String> pages) {
        List<String> text = new ArrayList<>();
        List<Integer> page = new ArrayList<>();
        for (int p = 0; p < pages.size(); p++) {
            for (String line : SentenceSplitter.split(pages.get(p))) {
                text.add(line);
                page.add(p + 1);
            }
        }
        return new Lines(text, page);
    }

    /** 금액(원·%) */
    private static final java.util.regex.Pattern MONEY = java.util.regex.Pattern.compile("(원|%)$");

    /** ■ 줄 아래에서 금액(원·%)이 든 첫 줄. 다음 ■ 줄을 만나면 없음 */
    private static int amountLine(List<String> lines, int from) {
        for (int i = from; i < lines.size() && i < from + 8; i++) {
            if (lines.get(i).strip().startsWith("■")) {
                return -1;
            }
            if (RevisionChecker.numbers(lines.get(i)).keySet().stream()
                    .anyMatch(n -> MONEY.matcher(n).find())) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOf(int[] origin, int original, int fallback) {
        for (int j = 0; j < origin.length; j++) {
            if (origin[j] == original) {
                return j;
            }
        }
        return fallback;
    }

    private static String cut(String s, int n) {
        String t = s.replace('|', '/').replaceAll("\\s+", " ");
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}
