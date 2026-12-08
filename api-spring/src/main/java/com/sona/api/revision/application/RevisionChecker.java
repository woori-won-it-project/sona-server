package com.sona.api.revision.application;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 수정안 코드 검사 (파일럿 revise_doc.py check 와 같은 기준). 하나라도 걸리면 다시 만든다.
 * <ul>
 *   <li>원문의 숫자(단위 포함)가 모두 남아 있다 - 사실을 지우지 않음 (규칙 1)
 *   <li>원문에 없던 숫자가 없다 - 사실을 더하지 않음 (규칙 1)
 *   <li>원문에 있던 핵심 문구가 글자 그대로 남아 있다 (규칙 6)
 *   <li>경고 줄은 허용된 문항에만, 한 줄만 (규칙 8, 9)
 *   <li>원문과 글자가 똑같거나, 원문을 두 번 넣지 않는다
 * </ul>
 */
public final class RevisionChecker {

    static final String WARNING = "⚠️";

    /** 원문이 이보다 짧으면(공백 빼고) 두 번 나와도 따지지 않는다. "50%" 같은 짧은 원문은 다시 쓰는 게 자연스럽다 */
    static final int MIN_REPEAT = 15;

    /** 숫자 + 단위. 파일럿의 NUM 과 같다 */
    private static final Pattern NUMBER = Pattern.compile("\\d[\\d,.]*\\s?(?:%|일|년|세|회|개월|만원|원|차년도|배)");

    private RevisionChecker() {}

    /** @return 문제 목록. 비어 있으면 통과 */
    public static List<String> problems(
            String original, String revised, List<String> keyPhrases, boolean warningAllowed) {
        List<String> out = new ArrayList<>();
        if (revised == null || revised.isBlank()) {
            out.add("수정안이 비어 있습니다");
            return out;
        }
        String sameOriginal = compact(original);
        String sameRevised = compact(revised);
        if (sameRevised.equals(sameOriginal)) {
            // 원문과 글자가 같으면 담당자에게 보여 줄 것이 없고, 전후 비교에도 잡히지 않는다
            out.add("수정안이 원문과 똑같습니다. 소비자가 헷갈린 점을 풀어 고쳐 쓰세요");
        } else if (sameOriginal.length() >= MIN_REPEAT && count(sameRevised, sameOriginal) > 1) {
            out.add("원문을 두 번 넣었습니다. 원문은 한 번만 두고 덧붙일 말만 쓰세요");
        }
        Map<String, Integer> before = numbers(original);
        Map<String, Integer> after = numbers(revised);
        List<String> lost =
                before.keySet().stream().filter(k -> !after.containsKey(k)).toList();
        List<String> added =
                after.keySet().stream().filter(k -> !before.containsKey(k)).toList();
        if (!lost.isEmpty()) {
            out.add("사라진 숫자 " + lost + " (규칙 1: 사실을 빼지 않음)");
        }
        if (!added.isEmpty()) {
            out.add("새로 생긴 숫자 " + added + " (규칙 1: 사실을 더하지 않음)");
        }
        String compactOriginal = compact(original);
        String compactRevised = compact(revised);
        for (String phrase : keyPhrases) {
            String p = compact(phrase);
            if (!p.isEmpty() && compactOriginal.contains(p) && !compactRevised.contains(p)) {
                out.add("핵심 문구가 사라짐 '" + phrase.strip() + "' (규칙 6)");
            }
        }
        int warnings = count(revised, WARNING);
        if (warnings > 0 && !warningAllowed) {
            out.add("이 문항에는 경고 줄을 쓰면 안 됩니다 (규칙 9)");
        } else if (warnings > 1) {
            out.add("경고 줄이 " + warnings + "개입니다. 한 줄만 씁니다 (규칙 8)");
        }
        return out;
    }

    /** 숫자별 개수. PDF 변환에서 '10회'가 '10.회'처럼 깨진 경우는 같은 숫자로 본다 */
    static Map<String, Integer> numbers(String text) {
        Map<String, Integer> out = new LinkedHashMap<>();
        Matcher m = NUMBER.matcher(text == null ? "" : text);
        while (m.find()) {
            String key = m.group().replaceAll("\\s+", "").replaceAll("\\.(?=\\D)", "");
            out.merge(key, 1, Integer::sum);
        }
        return out;
    }

    private static String compact(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "");
    }

    private static int count(String text, String token) {
        int n = 0;
        for (int i = text.indexOf(token); i >= 0; i = text.indexOf(token, i + token.length())) {
            n++;
        }
        return n;
    }
}
