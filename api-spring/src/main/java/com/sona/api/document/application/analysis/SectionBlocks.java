package com.sona.api.document.application.analysis;

import com.sona.api.document.application.analysis.SectionText.Line;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * section 방식 블록 나누기 (이슈 #84). 상품요약서를 다음 줄에서 나눈다.
 *
 * <ol>
 *   <li>장 제목: {@code 1. 상품의 특이사항 …} 처럼 번호가 1부터 차례로 이어지고, 상품요약서 장 이름 말({@link #CHAPTER_WORDS})이 있는 줄만.
 *       본문 안의 번호 목록(예: "3. 항암약물치료비", 1장 안의 "2. 보험기간, …")은 걸러진다 (이슈 #124)
 *   <li>지급사유 장 안의 하위 제목: {@code 가. / 나. / 다.} 처럼 글자가 차례로 이어지고 제목 말({@link #SUBSECTION_WORDS})이 있는 줄만
 *       (특약 안의 "가. 남성형", 본문 "다. 다만, …" 같은 줄은 걸러짐)
 *   <li>지급사유 장 안의 상품 머리 줄: {@code -. 무배당…}, {@code ■ 무배당…} 처럼 기호 + 무배당. 이름에 "특약"이 있으면 특약, 없으면 주계약
 * </ol>
 *
 * 첫 장 제목 앞(표지 등)은 PREFACE 블록이 된다. 블록 글은 머리 줄을 포함한다.
 */
final class SectionBlocks {
    static final int MAX_TITLE_LENGTH = 40;
    private static final Pattern CHAPTER = Pattern.compile("^(\\d{1,2})\\s*\\.\\s*(\\S.*)$");
    private static final Pattern SUBSECTION = Pattern.compile("^([가-하])\\s*\\.\\s*(\\S.*)$");
    private static final Pattern PRODUCT_HEAD = Pattern.compile("^[-■□▶◆●]\\s*\\.?\\s*(무배당.*)$");
    /** 동양생명 상품요약서 장 이름에 들어가는 말 (공백 없이 비교) */
    static final List<String> CHAPTER_WORDS =
            List.of("특이사항", "자격요건", "지급사유", "산출기초", "배당", "해약환급금", "보험가격지수", "보장범위지수");
    /** 지급사유 장 하위 제목에 들어가는 말 (공백 없이 비교) */
    static final List<String> SUBSECTION_WORDS = List.of("구성", "지급사유", "지급제한", "보장내용");

    private static final String LETTERS = "가나다라마바사아자차카타파하";
    static final String PAYOUT_CHAPTER_KEYWORD = "지급사유";

    private SectionBlocks() {}

    enum Kind {
        PREFACE,
        CHAPTER,
        SUBSECTION,
        MAIN,
        RIDER
    }

    /** chapter: 장 번호 (PREFACE 는 0), chapterTitle: 그 장의 제목 */
    record Block(Kind kind, int chapter, String chapterTitle, String title, int startPage, int endPage, String text) {

        /** 공백·줄바꿈을 뺀 글자 수 */
        int chars() {
            return (int)
                    text.codePoints().filter(c -> !Character.isWhitespace(c)).count();
        }

        /** 공백·줄바꿈을 넣은 글자 수 (줄 사이는 줄바꿈 1자) */
        int length() {
            return text.length();
        }
    }

    static List<Block> split(List<Line> lines) {
        var blocks = new ArrayList<Block>();
        var builder = new Builder(
                Kind.PREFACE, 0, "", "", lines.isEmpty() ? 1 : lines.getFirst().page());
        int chapter = 0;
        String chapterTitle = "";
        int letter = -1;
        for (Line line : lines) {
            String text = line.text();
            var chapterMatch = CHAPTER.matcher(text);
            if (chapterMatch.matches()
                    && text.length() <= MAX_TITLE_LENGTH
                    && Integer.parseInt(chapterMatch.group(1)) == chapter + 1
                    && hasAny(chapterMatch.group(2), CHAPTER_WORDS)) {
                builder.addTo(blocks);
                chapter++;
                chapterTitle = text;
                letter = -1;
                builder = new Builder(Kind.CHAPTER, chapter, chapterTitle, text, line.page()).line(line);
                continue;
            }
            boolean payout = chapterTitle.contains(PAYOUT_CHAPTER_KEYWORD);
            var subsectionMatch = SUBSECTION.matcher(text);
            if (payout
                    && subsectionMatch.matches()
                    && text.length() <= MAX_TITLE_LENGTH * 2
                    && LETTERS.indexOf(subsectionMatch.group(1)) == letter + 1
                    && hasAny(subsectionMatch.group(2), SUBSECTION_WORDS)) {
                builder.addTo(blocks);
                letter++;
                builder = new Builder(Kind.SUBSECTION, chapter, chapterTitle, text, line.page()).line(line);
                continue;
            }
            var productMatch = PRODUCT_HEAD.matcher(text);
            if (payout && productMatch.matches() && text.length() <= MAX_TITLE_LENGTH * 2) {
                builder.addTo(blocks);
                Kind kind = productMatch.group(1).contains("특약") ? Kind.RIDER : Kind.MAIN;
                builder = new Builder(kind, chapter, chapterTitle, text, line.page()).line(line);
                continue;
            }
            builder.line(line);
        }
        builder.addTo(blocks);
        return List.copyOf(blocks);
    }

    private static boolean hasAny(String title, List<String> words) {
        String compact = title.replaceAll("\\s+", "");
        return words.stream().anyMatch(compact::contains);
    }

    private static final class Builder {
        private final Kind kind;
        private final int chapter;
        private final String chapterTitle;
        private final String title;
        private final int startPage;
        private int endPage;
        private final StringBuilder text = new StringBuilder();

        Builder(Kind kind, int chapter, String chapterTitle, String title, int startPage) {
            this.kind = kind;
            this.chapter = chapter;
            this.chapterTitle = chapterTitle;
            this.title = title;
            this.startPage = startPage;
            this.endPage = startPage;
        }

        Builder line(Line line) {
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(line.text());
            endPage = line.page();
            return this;
        }

        void addTo(List<Block> blocks) {
            if (!text.isEmpty()) {
                blocks.add(new Block(kind, chapter, chapterTitle, title, startPage, endPage, text.toString()));
            }
        }
    }
}
