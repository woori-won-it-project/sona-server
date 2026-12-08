package com.sona.api.document.application;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 표를 칸 단위로 읽은 글({@link PdfTables})을 담당자 화면에 보여 줄 모양으로 정리한다 (이슈 #209).
 *
 * <p>표를 읽으면 칸마다 "지급금액: 조건 → 금액" 처럼 열 제목이 붙는다. 근거가 여러 칸이면 "지급금액:" 이 줄마다 되풀이되어, 실제 문서에 없는
 * 글이 근거처럼 보이고 수정 제안의 바꾸기 전·후 비교에서 지워진 글처럼 보였다. 같은 열 제목이 두 번 이상 나오면 "[지급금액]" 한 줄로 묶고 칸을 줄마다
 * 나눈다. 저장된 글은 바꾸지 않고 화면에 내려 보낼 때만 쓴다.
 */
public final class TableText {

    /**
     * 줄 처음이나 공백 뒤의 짧은 열 제목(공백 없는 16자 이하)과 쌍점. ■ 줄(첫 열 제목)과 'Q :' 처럼 공백 뒤 쌍점은 아니다. 공백을 허용하면
     * "→ 특약보험가입금액 지급금액:" 처럼 칸 글 끝과 다음 열 제목이 하나의 제목으로 잡혔다
     */
    private static final Pattern LABEL = Pattern.compile("(?:^|(?<=\\s))([^\\s:■→][^\\s:]{0,15}): ");

    private TableText() {}

    public static String readable(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        Matcher m = LABEL.matcher(text);
        while (m.find()) {
            counts.merge(m.group(1), 1, Integer::sum);
        }
        String label = counts.entrySet().stream()
                .filter(e -> e.getValue() >= 2)
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
        if (label == null) {
            return text;
        }
        String[] parts = text.split("(?:^|\\s+)" + Pattern.quote(label) + ": ", -1);
        StringBuilder out = new StringBuilder();
        if (!parts[0].isBlank()) {
            out.append(parts[0].strip()).append('\n');
        }
        out.append('[').append(label).append(']');
        for (int i = 1; i < parts.length; i++) {
            if (!parts[i].isBlank()) {
                out.append('\n').append(parts[i].strip());
            }
        }
        return out.toString();
    }
}
