package com.sona.api.persona.engine;

import com.sona.api.persona.domain.FinancialLiteracy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 페르소나가 글을 읽는 규칙 (spec 4.7, 파일럿 c_tune.py 확정 설정 luna_m17, 이슈 #30).
 * 잘못된 믿음을 넣지 않고 정보를 '덜어 내기'만 한다. 무엇을 믿을지는 AI 가 남은 정보로 짐작한다.
 *
 * <ol>
 *   <li>문장 읽기: 꼼꼼함·위치·형식·종류 + 금융지식 단계 보정으로 정한 확률로 문장마다 읽을지 정한다 ({@link ReadingRules})
 *   <li>내용 단위 놓치기: 질문별 핵심 문구를 볼 확률 =
 *       (0.2 + 꼼꼼함 + 단계 보너스 + 개인 점수 보정) x 주의 배수(1 - 0.6 × (1 - 나이 배수)) x 형식 가중치, 최대 1 (나이 배수는 1로 자르기 '전에' 곱한다).
 *       놓치면 그 문구가 든 문장을 모두 가린다
 *   <li>긴 문장 자르기: 금융지식 하 100자, 중·상 그대로
 *   <li>어려운 용어 가리기: 하 40%, 중 10%, 상 없음 → □□
 *   <li>메모 한도: 설명서 길이 x 단계 비율(상 50 · 중 25 · 하 5%) x 꼼꼼함 계수(0.6~1.4) x 나이 배수
 * </ol>
 *
 * 숫자 중 나이 배수·나이대 꼼꼼함은 설문 근거가 있고, 나머지는 목표 정답률(상 80 · 중 60 · 하 40)에 맞춘 가정값이다
 * (persona-pilot/EVIDENCE.md 8-29 ~ 8-47).
 */
public final class PersonaReader {

    static final double UNIT_BASE = 0.2;
    static final double DILIGENCE_LOW = 0.30;
    static final double DILIGENCE_HIGH = 0.75;
    static final String MASK = "□□";
    static final String CUT_MARK = "…";
    /** 재실험에서 고쳐 쓴 문장은 조금 더 읽기 쉽다고 본다 (문구 다듬기도 작게나마 효과가 나도록) */
    static final double REWRITE_EASE = 1.1;
    /** 긴 문장을 나눴거나 크게 줄였으면 조금 더 (나눈 문장은 같은 원래 문장을 가리키고, 줄인 문장은 원래의 70% 이하) */
    static final double SPLIT_EASE = 1.2;

    static final double SHORTER_RATIO = 0.7;
    /** 고친 문장의 형식(괄호 → 본문 등)으로 오르는 폭의 상한: 원래 값의 이 배수까지 */
    static final double FORM_GAIN_CAP = 1.3;

    private PersonaReader() {}

    /** 메모 한도를 이 글의 길이로 정한다 (첫 실험) */
    public static ReadResult read(PersonaProfile p, String text, List<ContentUnit> units, List<String> hardTerms) {
        return read(p, text, units, hardTerms, text.length());
    }

    /**
     * @param memoDocChars 메모 한도를 정할 설명서 길이. 재실험에서는 첫 실험 설명서 길이를 넘겨, 고친 설명서가 길어져도
     *     같은 사람의 기억 용량이 늘지 않게 한다
     */
    public static ReadResult read(
            PersonaProfile p, String text, List<ContentUnit> units, List<String> hardTerms, int memoDocChars) {
        return read(p, text, units, hardTerms, memoDocChars, null);
    }

    /**
     * 재실험: 첫 실험 설명서({@code baseline})와 맞대어 읽는다 (이슈 #164).
     * <ul>
     *   <li>고친 문장은 원래 문장의 읽기 제비('귀찮음')를 그대로 쓴다. 글자가 바뀌었다고 제비를 새로 뽑지 않는다
     *   <li>고친 문장의 읽을 확률은 원래 문장보다 낮아지지 않는다 (예외 낱말이 새로 들어가거나 위치가 밀려도)
     *   <li>질문 핵심 내용이 눈에 띄는 정도도 원래보다 낮아지지 않는다
     * </ul>
     * 그래서 수정으로 확률이 오르면 읽는 사람은 늘기만 하고, 얼마나 느는지는 수정 종류(경고 줄 1.3배, 괄호에서 꺼내기 2배,
     * 문구만 다듬기 그대로)가 정한다.
     *
     * @param baseline 첫 실험 설명서 글. null 이면 첫 실험처럼 읽는다
     */
    public static ReadResult read(
            PersonaProfile p,
            String text,
            List<ContentUnit> units,
            List<String> hardTerms,
            int memoDocChars,
            String baseline) {
        List<String> sentences = SentenceSplitter.split(text);
        int n = sentences.size();
        boolean[] read = new boolean[n];
        List<String> before = baseline == null ? null : SentenceSplitter.split(baseline);
        int[] origin = before == null ? null : SentenceAligner.align(before, sentences);

        // 1. 문장 읽기 (첫 문장은 늘 읽는다)
        double readBonus = readBonus(p.literacy());
        for (int i = 0; i < n; i++) {
            String s = sentences.get(i);
            double prob = i == 0 ? 1.0 : ReadingRules.probability(i, n, s, p.diligence(), p.disposition(), readBonus);
            String drawn = s;
            if (origin != null && origin[i] >= 0) {
                int o = origin[i];
                drawn = before.get(o);
                double was = o == 0
                        ? 1.0
                        : ReadingRules.probability(o, before.size(), drawn, p.diligence(), p.disposition(), readBonus);
                prob = drawn.equals(s)
                        ? Math.max(prob, was)
                        : Math.min(1.0, rewrittenValue(prob, was, ease(i, sentences, origin, before)));
            }
            read[i] = SeededRandom.next(p.seed(), "READ:" + drawn) < prob;
        }

        // 2. 내용 단위 놓치기
        List<String> missed = new ArrayList<>();
        for (ContentUnit unit : units) {
            double shown = before == null || before.stream().noneMatch(unit::appearsIn)
                    ? prominence(unit, sentences)
                    : Math.max(rerunProminence(unit, sentences, origin, before), prominence(unit, before));
            double catchProb = catchProbability(p, shown);
            if (SeededRandom.next(p.seed(), "UNIT:" + unit.key()) < catchProb) {
                continue;
            }
            missed.add(unit.key());
            for (int i = 0; i < n; i++) {
                if (read[i] && unit.appearsIn(sentences.get(i))) {
                    read[i] = false;
                }
            }
        }

        // 근거 문장을 하나라도 읽은 내용 단위 (리포트용, 자르기·가리기 전 기준)
        List<String> seenUnits = new ArrayList<>();
        for (ContentUnit unit : units) {
            for (int i = 0; i < n; i++) {
                if (read[i] && unit.appearsIn(sentences.get(i))) {
                    seenUnits.add(unit.key());
                    break;
                }
            }
        }

        // 3. 긴 문장 자르기
        Integer limit = sentenceChars(p.literacy());
        int cut = 0;
        int readCount = 0;
        List<String> seen = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (!read[i]) {
                continue;
            }
            readCount++;
            String s = sentences.get(i);
            if (limit != null && s.length() > limit) {
                s = s.substring(0, limit) + CUT_MARK;
                cut++;
            }
            seen.add(s);
        }

        // 4. 어려운 용어 가리기 (긴 용어부터: 부분 겹침 방지)
        String seenText = String.join("\n", seen);
        double rate = maskRate(p.literacy());
        List<String> masked = new ArrayList<>();
        List<String> terms = new ArrayList<>(new LinkedHashSet<>(hardTerms));
        terms.sort(Comparator.comparingInt(String::length).reversed());
        for (String term : terms) {
            if (term.isBlank() || SeededRandom.next(p.seed(), "MASK:" + term) >= rate) {
                continue;
            }
            boolean hit = false;
            for (String variant : new LinkedHashSet<>(List.of(term, term.replace(" ", "")))) {
                if (seenText.contains(variant)) {
                    seenText = seenText.replace(variant, MASK);
                    hit = true;
                }
            }
            if (hit) {
                masked.add(term);
            }
        }

        int budget = memoBudget(memoDocChars, p.diligence(), p.literacy(), p.memoryFactor());
        return new ReadResult(seenText, readCount, n, missed, cut, masked, budget, seenUnits);
    }

    /**
     * 질문 관련 내용을 볼 확률 = (0.2 + 꼼꼼함 + 단계 보너스 + 개인 점수 보정) x 주의 배수(1 - 0.6 × (1 - 나이 배수)) x 형식 가중치, 최대 1.
     * 나이 배수는 1로 자르기 '전에' 곱한다. 자른 뒤 곱하면 상·중이 둘 다 1 → 같은 값이 되어 단계 차이가 사라졌다 (EVIDENCE.md 8-39)
     */
    static double catchProbability(PersonaProfile p, double prominence) {
        double raw = UNIT_BASE + p.diligence() + unitBonus(p.literacy()) + p.finDelta();
        // 메모 한도에는 나이 배수가 이미 적용된다. 핵심 문구 포착에는 그 차이의 60%만 반영한다.
        double attentionFactor = 1.0 - 0.6 * (1.0 - p.memoryFactor());
        return Math.min(1.0, raw * attentionFactor * prominence);
    }

    /**
     * 내용이 얼마나 눈에 띄게 쓰였나: 그 내용이 나오는 문장들 중 가장 눈에 띄는 형식의 가중치
     * (제목·⚠️ 경고 1.3 · 괄호·주석 0.5 · 보통 1.0). 괄호 속에만 있으면 더 잘 놓치고, 경고문에도 있으면 덜 놓친다.
     */
    static double prominence(ContentUnit unit, List<String> sentences) {
        return sentences.stream()
                .filter(unit::appearsIn)
                .mapToDouble(ReadingRules::formFactor)
                .max()
                .orElse(1.0);
    }

    /**
     * 고친 문장의 값(읽을 확률·눈에 띄는 정도): 원래보다 낮아지지 않고, 형식으로 오르는 폭은 원래의 {@link #FORM_GAIN_CAP} 배까지.
     * 그 위에 고쳐 쓴 만큼 읽기 쉬움을 곱한다
     */
    static double rewrittenValue(double now, double was, double ease) {
        double kept = Math.min(Math.max(now, was), was * FORM_GAIN_CAP);
        return kept * ease;
    }

    /** 고쳐 쓴 문장의 읽기 쉬움: 나눴거나 크게 줄였으면 {@link #SPLIT_EASE}, 아니면 {@link #REWRITE_EASE} */
    static double ease(int i, List<String> sentences, int[] origin, List<String> before) {
        int o = origin[i];
        boolean split = (i > 0 && origin[i - 1] == o) || (i + 1 < origin.length && origin[i + 1] == o);
        boolean shorter = sentences.get(i).length() <= before.get(o).length() * SHORTER_RATIO;
        return split || shorter ? SPLIT_EASE : REWRITE_EASE;
    }

    /** 재실험에서 내용이 눈에 띄는 정도: 고친 문장은 {@link #rewrittenValue}, 그대로·새 문장(경고 줄)은 형식 그대로 */
    static double rerunProminence(ContentUnit unit, List<String> sentences, int[] origin, List<String> before) {
        double best = 0.0;
        boolean found = false;
        for (int i = 0; i < sentences.size(); i++) {
            String s = sentences.get(i);
            if (!unit.appearsIn(s)) {
                continue;
            }
            found = true;
            double form = ReadingRules.formFactor(s);
            int o = origin[i];
            if (o >= 0 && !before.get(o).equals(s)) {
                form = rewrittenValue(form, ReadingRules.formFactor(before.get(o)), ease(i, sentences, origin, before));
            }
            best = Math.max(best, form);
        }
        return found ? best : 1.0;
    }

    /** 메모 글자 수 한도 = 설명서 길이 x 단계 비율 x 꼼꼼함 계수(0.6 ~ 1.4) x 나이 배수 */
    public static int memoBudget(int docChars, double diligence, FinancialLiteracy literacy, double memoryFactor) {
        double t = Math.min(1.0, Math.max(0.0, (diligence - DILIGENCE_LOW) / (DILIGENCE_HIGH - DILIGENCE_LOW)));
        return (int) Math.round(docChars * memoRatio(literacy) * (0.6 + 0.8 * t) * memoryFactor);
    }

    static double memoRatio(FinancialLiteracy literacy) {
        return switch (literacy) {
            case LOW -> 0.05;
            case MEDIUM -> 0.25;
            case HIGH -> 0.5;
        };
    }

    /**
     * 메모를 몇 구간으로 나눠 적나: 상 4 · 중 3 · 하 1. 한 번에 적으면 앞부분에서 한도가 차서 설명서 뒷부분이 아무에게도
     * 남지 않았다 (EVIDENCE.md 8-21). 꼼꼼한 사람은 끝까지 고르게 적는다고 본다
     */
    public static int memoChunks(FinancialLiteracy literacy) {
        return switch (literacy) {
            case LOW -> 1;
            case MEDIUM -> 3;
            case HIGH -> 4;
        };
    }

    /** 본 글을 줄 수 기준으로 n 구간으로 나눈다 (빈 구간은 뺀다) */
    public static List<String> splitForMemo(String seenText, int chunks) {
        String[] lines = seenText.split("\n", -1);
        int size = (int) Math.ceil((double) lines.length / Math.max(1, chunks));
        List<String> parts = new ArrayList<>();
        for (int start = 0; start < lines.length; start += size) {
            String part = String.join("\n", List.of(lines).subList(start, Math.min(lines.length, start + size)));
            if (!part.isBlank()) {
                parts.add(part);
            }
        }
        return parts;
    }

    /** 핵심 내용을 볼 확률에 더하는 값: 이해 수준이 높을수록 핵심을 알아본다 */
    static double unitBonus(FinancialLiteracy literacy) {
        return switch (literacy) {
            case LOW -> 0.15;
            case MEDIUM -> 0.3;
            case HIGH -> 0.5;
        };
    }

    /** 문장 읽을 확률 기본값에 더하는 값 */
    static double readBonus(FinancialLiteracy literacy) {
        return switch (literacy) {
            case LOW -> 0.0;
            case MEDIUM -> 0.1;
            case HIGH -> 0.2;
        };
    }

    /** AI 가 한도보다 많이 써도 코드가 앞에서부터 한도만큼만 남긴다 */
    public static List<String> cutMemo(List<String> memo, int budget) {
        List<String> out = new ArrayList<>();
        int used = 0;
        for (String m : memo) {
            if (used >= budget) {
                break;
            }
            int room = budget - used;
            out.add(m.length() <= room ? m : m.substring(0, room) + CUT_MARK);
            used += Math.min(m.length(), room);
        }
        return out;
    }

    /** 금융지식 단계별로 한 문장에서 읽을 수 있는 글자 수. null 이면 끝까지 */
    static Integer sentenceChars(FinancialLiteracy literacy) {
        return switch (literacy) {
            case LOW -> 100;
            case MEDIUM, HIGH -> null;
        };
    }

    static double maskRate(FinancialLiteracy literacy) {
        return switch (literacy) {
            case LOW -> 0.4;
            case MEDIUM -> 0.1;
            case HIGH -> 0.0;
        };
    }
}
