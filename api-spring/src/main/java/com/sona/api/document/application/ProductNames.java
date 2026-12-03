package com.sona.api.document.application;

import com.sona.api.document.application.DocumentStorage.UploadSource;
import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

/**
 * 약관·상품설명서 앞 쪽에서 상품명을 뽑고 비교한다 (이슈 #126). AI 를 부르지 않고 글자 모양과 패턴만 본다.
 *
 * <ol>
 *   <li>표지 제목: 앞 2쪽에서 글자가 가장 큰 줄들. "…보험" 또는 "…보험(갱신형)" 으로 끝나야 상품명으로 본다
 *   <li>본문 패턴: "무배당·유배당·(무)·(유) … 보험"
 * </ol>
 *
 * 실제 문서: 약관 표지 36pt "무배당엔젤 / New독특한암치료보험(갱신형)", 상품요약서 표지 18pt "상품요약서 /
 * 무배당우리WON하는암보험", 삼성화재 약관 표지 55pt "실손의료비보험".
 */
public final class ProductNames {

    static final int PAGES = 2;
    /** 글자 크기 위에서 몇 단계까지 표지 제목 후보로 볼지 */
    private static final int TITLE_TIERS = 3;

    private static final int MAX_NAME_LENGTH = 60;
    private static final int MIN_KEY_LENGTH = 3;

    private static final Pattern BRACKETED = Pattern.compile("[(\\[（【「<〈][^)\\]）】」>〉]*[)\\]）】」>〉]");
    private static final Pattern DOCUMENT_KIND = Pattern.compile("상품설명서|상품요약서|보통약관|특별약관|약관|설명서|요약서");
    private static final Pattern DIVIDEND = Pattern.compile("무배당|유배당");
    /** 제목이 상품명으로 끝나는지: "…보험" 뒤에 괄호 묶음만 올 수 있다 */
    private static final Pattern TITLE_NAME = Pattern.compile("보험(\\s*[(\\[（][^)\\]）]*[)\\]）])*$");

    private static final Pattern PREFIXED_NAME = Pattern.compile("(?:무배당|유배당|\\([무유]\\))\\s?"
            + "[가-힣A-Za-z0-9][가-힣A-Za-z0-9 ]{0,30}?보험"
            // "보험약관·보험료·보험금 …" 처럼 뒤에 붙은 말이 있으면 상품명 끝이 아니다
            + "(?!약관|료|금|계약|회사|사|가입|기간|나이|수익|대상|업|종목)"
            + "(?:\\s?\\([^)]{1,15}\\))?");

    private ProductNames() {}

    /** PDF 앞 2쪽에서 상품명을 뽑는다. 읽을 수 없으면 빈 값 */
    public static Optional<String> read(UploadSource source) throws IOException {
        byte[] bytes;
        try (var input = source.open()) {
            bytes = input.readNBytes(DocumentUploadValidator.MAX_FILE_SIZE + 1);
        }
        try (var pdf = Loader.loadPDF(new RandomAccessReadBuffer(bytes), IOUtils.createTempFileOnlyStreamCache())) {
            if (!pdf.getCurrentAccessPermission().canExtractContent()) {
                return Optional.empty();
            }
            var stripper = new TitleStripper();
            stripper.setSortByPosition(false);
            stripper.setStartPage(1);
            stripper.setEndPage(Math.min(PAGES, pdf.getNumberOfPages()));
            String text = stripper.getText(pdf);
            return extract(stripper.lines, text);
        }
    }

    /** 표지 제목 → 본문 패턴 순서로 찾는다 */
    static Optional<String> extract(List<TitleLine> lines, String text) {
        return fromTitles(lines).or(() -> fromText(text));
    }

    static Optional<String> fromTitles(List<TitleLine> lines) {
        List<Float> sizes = lines.stream()
                .map(TitleLine::size)
                .distinct()
                .sorted(Comparator.reverseOrder())
                .limit(TITLE_TIERS)
                .toList();
        for (float size : sizes) {
            StringBuilder joined = new StringBuilder();
            for (TitleLine line : lines) {
                if (line.size() == size) {
                    joined.append(' ').append(line.text());
                }
            }
            String name = display(joined.toString());
            if (name.length() <= MAX_NAME_LENGTH
                    && TITLE_NAME.matcher(name).find()
                    && key(name).length() >= MIN_KEY_LENGTH) {
                return Optional.of(name);
            }
        }
        return Optional.empty();
    }

    static Optional<String> fromText(String text) {
        var matcher = PREFIXED_NAME.matcher(nfc(text).replaceAll("\\s+", " "));
        while (matcher.find()) {
            String name = display(matcher.group());
            if (key(name).length() >= MIN_KEY_LENGTH) {
                return Optional.of(name);
            }
        }
        return Optional.empty();
    }

    /**
     * 비교용 이름: 괄호 묶음·무배당/유배당·문서 종류 말(약관·설명서·요약서)·숫자(버전·연도)·공백·기호를 지우고 소문자로.
     */
    public static String key(String name) {
        String key = nfc(name).toLowerCase();
        key = BRACKETED.matcher(key).replaceAll("");
        key = DIVIDEND.matcher(key).replaceAll("");
        key = DOCUMENT_KIND.matcher(key).replaceAll("");
        key = key.replaceAll("[^가-힣a-z]", "");
        // "실손의료비보험 보험약관" 에서 약관을 지우면 보험이 두 번 남는다
        return key.replace("보험보험", "보험");
    }

    /** 정규화한 이름이 같거나 한쪽이 다른 쪽을 포함하면 같은 상품 */
    public static boolean sameProduct(String first, String second) {
        String a = key(first);
        String b = key(second);
        return !a.isEmpty() && !b.isEmpty() && (a.contains(b) || b.contains(a));
    }

    /** 화면·로그용 이름: 공백을 하나로, 앞뒤 문서 종류 말을 뺀다 */
    private static String display(String raw) {
        String name = nfc(raw).replaceAll("\\s+", " ").strip();
        name = name.replaceAll("^(?:(?:상품설명서|상품요약서|보험약관|보통약관|약관)\\s*)+", "");
        name = name.replaceAll("(?:\\s*(?:상품설명서|상품요약서|보험약관|보통약관|약관))+$", "");
        return name.strip();
    }

    private static String nfc(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC);
    }

    /** 한 줄(PDFBox 가 한 번에 내보내는 글 덩어리)과 그 줄에서 가장 큰 글자 크기 */
    record TitleLine(float size, String text) {}

    private static final class TitleStripper extends PDFTextStripper {
        private final List<TitleLine> lines = new ArrayList<>();

        @Override
        protected void writeString(String text, List<TextPosition> positions) throws IOException {
            super.writeString(text, positions);
            if (text.isBlank()) {
                return;
            }
            float size = 0;
            for (TextPosition position : positions) {
                size = Math.max(size, position.getFontSizeInPt());
            }
            // 같은 제목이 소수점 차이로 다른 크기가 되지 않게 0.5pt 단위로 묶는다
            lines.add(new TitleLine(Math.round(size * 2) / 2f, text.strip()));
        }
    }
}
