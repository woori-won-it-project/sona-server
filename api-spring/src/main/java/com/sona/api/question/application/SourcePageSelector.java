package com.sona.api.question.application;

import java.text.Normalizer;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * 큰 문서에서 직접 작성 질문과 관련된 쪽만 고른다 (이슈 #228).
 *
 * <p>통합약관은 1,500쪽·200만 자 가까이 되어 통째로 GPT 에 넣을 수 없다. 질문 낱말을 두 글자씩 끊어 쪽마다 점수를 매기고(흔한 낱말은
 * 낮게), 쪽 맨 윗줄(특약 이름이 붙는 머리줄)에 있으면 더 높게 본다. 점수 높은 쪽과 그 다음 쪽(이어지는 표)을 글자 상한까지 담는다. 문서
 * 전체가 상한 안이면 전부 돌려준다.
 */
final class SourcePageSelector {
    private static final Pattern SPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    /** 질문 끝맺음·의문 낱말. 약관에는 거의 없어 흔치 않은 낱말로 잘못 높게 잡힌다 */
    private static final Set<String> QUESTION_WORDS = Set.of(
            "얼마", "얼마인가요", "얼마입니까", "얼마나", "몇", "무엇", "무엇인가요", "언제", "어떻게", "인가요", "입니까", "있나요", "있습니까", "되나요", "됩니까",
            "받나요", "받을", "받습니까", "수", "나요", "까지", "최대", "최소");
    /** 낱말 끝에 붙는 조사. 긴 것부터 뗀다 */
    private static final List<String> PARTICLES = List.of(
            "에서는", "에서", "으로는", "으로", "에는", "에게", "까지", "부터", "보다", "은", "는", "이", "가", "을", "를", "에", "의", "로", "도",
            "만", "와", "과");
    /** 머리줄에 질문 낱말이 있으면 본문보다 이만큼 더 친다 */
    private static final double HEADER_WEIGHT = 2.0;

    private SourcePageSelector() {}

    /**
     * @param pages 쪽별 글 (0번이 1쪽)
     * @return 고른 쪽 번호(1부터), 쪽 순서대로
     */
    static List<Integer> select(String questionText, List<String> pages, int maxChars) {
        int total = pages.stream().mapToInt(String::length).sum();
        if (total <= maxChars) {
            return IntStream.rangeClosed(1, pages.size()).boxed().toList();
        }
        var terms = terms(questionText);
        var bodies = pages.stream().map(SourcePageSelector::compact).toList();
        var headers = pages.stream().map(SourcePageSelector::header).toList();
        var idf = idf(terms, bodies);

        double[] scores = new double[pages.size()];
        for (int i = 0; i < pages.size(); i++) {
            for (var term : terms) {
                double weight = idf.getOrDefault(term, 0.0);
                if (bodies.get(i).contains(term)) {
                    scores[i] += weight;
                }
                if (headers.get(i).contains(term)) {
                    scores[i] += weight * HEADER_WEIGHT;
                }
            }
        }
        var ranked = IntStream.range(0, pages.size())
                .filter(i -> scores[i] > 0)
                .boxed()
                .sorted(Comparator.<Integer>comparingDouble(i -> -scores[i]).thenComparing(i -> i))
                .toList();

        var chosen = new TreeSet<Integer>();
        int used = 0;
        for (int index : ranked) {
            for (int page : new int[] {index, index + 1}) {
                if (page >= pages.size() || chosen.contains(page + 1)) {
                    continue;
                }
                int length = pages.get(page).length();
                if (used + length > maxChars) {
                    continue;
                }
                chosen.add(page + 1);
                used += length;
            }
            if (used >= maxChars) {
                break;
            }
        }
        // 질문 낱말이 어느 쪽에도 없거나 모든 쪽에 있으면 점수로 가를 수 없다. 앞쪽부터 상한까지 담는다
        for (int page = 0; ranked.isEmpty() && page < pages.size(); page++) {
            int length = pages.get(page).length();
            if (used + length > maxChars) {
                break;
            }
            chosen.add(page + 1);
            used += length;
        }
        return List.copyOf(chosen);
    }

    /** 질문 낱말을 두 글자씩 끊은 조각. 의문 낱말은 빼고 조사는 뗀다 */
    static Set<String> terms(String questionText) {
        var out = new LinkedHashSet<String>();
        var matcher = WORD.matcher(Normalizer.normalize(questionText, Normalizer.Form.NFC));
        while (matcher.find()) {
            String word = stripParticle(matcher.group());
            if (word.length() < 2 || QUESTION_WORDS.contains(word)) {
                continue;
            }
            for (int i = 0; i + 2 <= word.length(); i++) {
                out.add(word.substring(i, i + 2));
            }
        }
        return out;
    }

    private static String stripParticle(String word) {
        if (QUESTION_WORDS.contains(word)) {
            return word;
        }
        for (var particle : PARTICLES) {
            if (word.length() > particle.length() + 1 && word.endsWith(particle)) {
                return word.substring(0, word.length() - particle.length());
            }
        }
        return word;
    }

    /** 흔한 조각일수록 낮게: log((쪽 수 + 1) / (그 조각이 있는 쪽 수 + 1)). 한 쪽에도 없으면 0 */
    private static Map<String, Double> idf(Set<String> terms, List<String> bodies) {
        var out = new HashMap<String, Double>();
        for (var term : terms) {
            long count = bodies.stream().filter(body -> body.contains(term)).count();
            out.put(term, count == 0 ? 0.0 : Math.log((bodies.size() + 1.0) / (count + 1.0)));
        }
        return out;
    }

    private static String header(String page) {
        return page.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .findFirst()
                .map(SourcePageSelector::compact)
                .orElse("");
    }

    private static String compact(String text) {
        return SPACE.matcher(Normalizer.normalize(text, Normalizer.Form.NFC)).replaceAll("");
    }
}
