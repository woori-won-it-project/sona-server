package com.sona.api.document.application.analysis;

import com.sona.api.global.openai.ResponsesClient.Pdf;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * section 방식 글 추출 (이슈 #84). 상품요약서를 PDF 에 적힌 순서대로 읽어(위치 정렬 끔) 쪽 번호가 붙은 줄 목록으로 만든다.
 * 줄 앞뒤 공백을 지우고, 표 칸 사이의 긴 공백(2칸 이상·탭·전각 공백·줄바꿈 없는 공백)은 한 칸으로 줄인다. 빈 줄은 버린다.
 */
final class SectionText {
    private static final Pattern ODD_SPACE = Pattern.compile("[\\t\\u00A0\\u3000]");
    private static final Pattern WIDE_SPACE = Pattern.compile(" {2,}");

    private SectionText() {}

    record Line(int page, String text) {}

    static List<Line> read(Pdf original, Runnable checkDeadline) throws IOException {
        try (var pdf = AnalysisPdf.open(original)) {
            return lines(pdf.readPages(checkDeadline, false));
        }
    }

    /** pages: 1쪽부터 차례로 쪽별 글 */
    static List<Line> lines(List<String> pages) {
        var lines = new ArrayList<Line>();
        for (int page = 0; page < pages.size(); page++) {
            for (String raw : pages.get(page).split("\\R")) {
                String text = clean(raw);
                if (!text.isEmpty()) {
                    lines.add(new Line(page + 1, text));
                }
            }
        }
        return List.copyOf(lines);
    }

    static String clean(String raw) {
        return WIDE_SPACE
                .matcher(ODD_SPACE.matcher(raw).replaceAll(" "))
                .replaceAll(" ")
                .strip();
    }
}
