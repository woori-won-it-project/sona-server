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
 *       (0.2 + 꼼꼼함 + 단계 보너스 + 개인 점수 보정) x 나이 배수 x 형식 가중치, 최대 1 (나이 배수는 1로 자르기 '전에' 곱한다).
 *       놓치면 그 문구가 든 문장을 모두 가린다
 *   <li>긴 문장 자르기: 금융지식 하 100자, 중·상 그대로
 *   <li>어려운 용어 가리기: 하 40%, 중 10%, 상 없음 → □□
 *   <li>메모 한도: 설명서 길이 x 단계 비율(상 50 · 중 25 · 하 5%) x 꼼꼼함 계수(0.6~1.4) x 나이 배수
 * </ol>
 *
 * 숫자 중 나이 배수·나이대 꼼꼼함은 설문 근거가 있고, 나머지는 목표 정답률(상 70~80 · 중 50~60 · 하 40 이상)에 맞춘 가정값이다
 * (persona-pilot/EVIDENCE.md 8-29 ~ 8-47).
 */
public final class PersonaReader {

    static final double UNIT_BASE = 0.2;
    static final double DILIGENCE_LOW = 0.30;
    static final double DILIGENCE_HIGH = 0.75;
    static final String MASK = "□□";
    static final String CUT_MARK = "…";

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
        List<String> sentences = SentenceSplitter.split(text);
        int n = sentences.size();
        boolean[] read = new boolean[n];

        // 1. 문장 읽기 (첫 문장은 늘 읽는다)
        double readBonus = readBonus(p.literacy());
        for (int i = 0; i < n; i++) {
            String s = sentences.get(i);
            double prob = i == 0 ? 1.0 : ReadingRules.probability(i, n, s, p.diligence(), p.disposition(), readBonus);
            read[i] = SeededRandom.next(p.seed(), "READ:" + s) < prob;
        }

        // 2. 내용 단위 놓치기
        List<String> missed = new ArrayList<>();
        for (ContentUnit unit : units) {
            double catchProb = catchProbability(p, prominence(unit, sentences));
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
     * 질문 관련 내용을 볼 확률 = (0.2 + 꼼꼼함 + 단계 보너스 + 개인 점수 보정) x 나이 배수 x 형식 가중치, 최대 1.
     * 나이 배수는 1로 자르기 '전에' 곱한다. 자른 뒤 곱하면 상·중이 둘 다 1 → 같은 값이 되어 단계 차이가 사라졌다 (EVIDENCE.md 8-39)
     */
    static double catchProbability(PersonaProfile p, double prominence) {
        double raw = UNIT_BASE + p.diligence() + unitBonus(p.literacy()) + p.finDelta();
        return Math.min(1.0, raw * p.memoryFactor() * prominence);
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
