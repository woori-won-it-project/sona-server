package com.sona.api.document.application;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

/**
 * PDF 쪽의 선 그은 표를 칸 단위로 읽어 "열 제목: 값" 줄로 바꾼다 (이슈 #169).
 *
 * <p>글자만 순서대로 뽑으면 표가 "최초 2회이후 / 500만원 150만원" 처럼 칸의 짝을 잃는다. 그래서 질문 생성·페르소나·수정 제안이 "최초 2회에
 * 500만원" 처럼 잘못 읽었다. 여기서는 쪽의 가로·세로선과 글자 위치로 칸을 찾고, 칸을 머리 줄(열 제목)과 행 제목(첫 열)에 맞춰
 * 아래처럼 쓴다.
 *
 * <pre>
 * ■ 암수술비
 *   지급사유: 피보험자가 … 수술을 받았을 때
 *   지급금액: 최초 500만원, 2회이후 150만원
 * </pre>
 *
 * <p>쪽을 넘어 이어지는 표(새 쪽 위쪽 첫 표에 머리 줄이 없음)는 앞 쪽 표의 열 제목과 마지막 행 제목을 이어 쓴다. 칸이 하나뿐인 테두리
 * 상자나 열이 하나인 것은 표로 보지 않고 글자 그대로 둔다.
 */
public final class PdfTables {

    /** 같은 선으로 보는 거리 (pt) */
    static final double EPS = 1.5;

    private PdfTables() {}

    /** 칸 (위 원점 좌표) */
    record Box(double l, double t, double r, double b) {
        boolean contains(double x, double y) {
            return l - EPS <= x && x <= r + EPS && t - EPS <= y && y <= b + EPS;
        }

        double cx() {
            return (l + r) / 2;
        }

        boolean touches(Box o) {
            boolean xOverlap = l <= o.r + 2 && o.l <= r + 2;
            boolean yOverlap = t <= o.b + 2 && o.t <= b + 2;
            return xOverlap && yOverlap;
        }
    }

    record Cell(Box box, String text) {}

    /** 표 하나: 칸들, 둘레, 읽기용 줄 */
    public record Table(Box bounds, List<Cell> cells, List<String> lines) {
        boolean covers(double x, double y) {
            return bounds.contains(x, y) && cells.stream().anyMatch(c -> c.box().contains(x, y));
        }
    }

    /** 다음 쪽으로 넘기는 표 정보: 열 제목(이름과 x 범위)과 마지막 행 제목 */
    public record Carry(List<Cell> header, String lastRowLabel, List<Double> edges) {}

    /** 한 쪽의 표들 */
    public static final class Page {
        static final Page EMPTY = new Page(List.of(), null);

        private final List<Table> tables;
        private final Carry carry;
        private final boolean[] written;

        Page(List<Table> tables, Carry carry) {
            this.tables = tables;
            this.carry = carry;
            this.written = new boolean[tables.size()];
        }

        public boolean isEmpty() {
            return tables.isEmpty();
        }

        public List<Table> tables() {
            return tables;
        }

        /** 다음 쪽에 넘길 정보 (이 쪽에 표가 없으면 null: 표가 끊긴 것으로 본다) */
        public Carry carry() {
            return carry;
        }

        /** 글자가 들어 있는 표 (없으면 null) */
        Table tableAt(TextPosition p) {
            double x = centerX(p);
            double y = centerY(p);
            for (Table t : tables) {
                if (t.covers(x, y)) {
                    return t;
                }
            }
            return null;
        }

        /** 이 표를 처음 만났으면 true (그때 읽기용 줄을 쓴다) */
        boolean firstVisit(Table t) {
            int i = tables.indexOf(t);
            if (written[i]) {
                return false;
            }
            written[i] = true;
            return true;
        }
    }

    /** 쪽의 표를 찾는다. prev 는 앞 쪽에서 넘어온 정보 (없으면 null) */
    public static Page detect(PDDocument document, PDPage page, int pageNo, Carry prev) throws IOException {
        Lines lines = new Lines(page);
        lines.processPage(page);
        if (lines.segs.size() < 4) {
            return Page.EMPTY;
        }
        Chars chars = new Chars();
        chars.setStartPage(pageNo);
        chars.setEndPage(pageNo);
        chars.getText(document);

        double width = page.getCropBox().getWidth();
        double height = page.getCropBox().getHeight();
        Map<Box, List<TextPosition>> byBox = new LinkedHashMap<>();
        for (TextPosition p : chars.chars) {
            Box b = box(centerX(p), centerY(p), lines.segs);
            if (b == null || b.r() - b.l() > width * 0.95 || b.b() - b.t() > height * 0.8) {
                continue;
            }
            byBox.computeIfAbsent(b, k -> new ArrayList<>()).add(p);
        }
        List<Cell> cells = new ArrayList<>();
        byBox.forEach((b, ps) -> {
            String text = cellText(ps);
            if (!text.isBlank()) {
                cells.add(new Cell(b, text));
            }
        });

        List<List<Cell>> groups = groups(cells, lines.segs, width * height);
        groups.sort(Comparator.comparingDouble(g -> bounds(g).t()));
        List<Table> tables = new ArrayList<>();
        Carry carry = prev;
        boolean first = true;
        for (List<Cell> group : groups) {
            Box bounds = bounds(group);
            long columns =
                    group.stream().map(c -> Math.round(c.box().l())).distinct().count();
            if (group.size() < 2 || columns < 2) {
                continue;
            }
            // 쪽 위쪽에서 바로 시작하는 첫 표만 앞 쪽 표가 이어진 것일 수 있다
            Carry from = first && bounds.t() < height * 0.3 ? carry : null;
            first = false;
            Layout layout = layout(group, from);
            tables.add(new Table(bounds, group, layout.lines()));
            carry = layout.carry();
        }
        return tables.isEmpty() ? Page.EMPTY : new Page(List.copyOf(tables), carry);
    }

    record Layout(List<String> lines, Carry carry) {}

    /** 칸 → 읽기용 줄 */
    static Layout layout(List<Cell> cells, Carry prev) {
        Box bounds = bounds(cells);
        List<Cell> top = cells.stream()
                .filter(c -> Math.abs(c.box().t() - bounds.t()) < 2)
                .sorted(Comparator.comparingDouble(c -> c.box().l()))
                .toList();
        // 머리 줄: 위 끝에 붙은 짧은 제목 칸이 둘 이상이고 숫자가 없다 (문단이 든 상자는 머리 줄이 아니다)
        boolean hasHeader = top.size() >= 2
                && top.stream()
                        .noneMatch(
                                c -> c.text().matches(".*[0-9].*") || c.text().length() > 25);
        // 앞 쪽 표가 이어진 것은 세로선(열 경계) 자리가 앞 표와 맞을 때만이다. 머리 줄 없는 다른 표(보험금 지급 예시 등)에
        // 앞 표의 "급부명·지급사유·지급금액" 을 씌우면 엉뚱한 글이 되고, 그 글로 문항까지 만들어졌다 (이슈 #177)
        // 같은 표: 세로선 자리가 앞 표와 맞고, 새 쪽에 머리 줄을 다시 그렸다면 그 제목도 같다
        boolean sameTable = prev != null
                && !prev.header().isEmpty()
                && sameColumns(cells, prev.edges())
                && (!hasHeader || sameTitles(top, prev.header()));
        boolean continues = !hasHeader && sameTable;
        List<Cell> header = hasHeader
                ? top.stream().map(c -> new Cell(c.box(), title(c.text()))).toList()
                : continues ? prev.header() : List.of();
        List<Cell> body =
                cells.stream().filter(c -> !hasHeader || !top.contains(c)).toList();
        if (body.isEmpty()) {
            return new Layout(
                    List.of("■ "
                            + String.join(" | ", header.stream().map(Cell::text).toList())),
                    null);
        }
        List<String> out = new ArrayList<>();

        if (header.isEmpty()) {
            // 머리 줄이 없는 표
            Map<Long, List<Cell>> byTop = new LinkedHashMap<>();
            // 위 끝이 1~2pt 어긋난 칸도 같은 줄로 (3pt 단위로 묶는다)
            body.stream()
                    .sorted(Comparator.comparingLong(
                                    (Cell c) -> Math.round(c.box().t() / 3))
                            .thenComparingDouble(c -> c.box().l()))
                    .forEach(c -> byTop.computeIfAbsent(Math.round(c.box().t() / 3), k -> new ArrayList<>())
                            .add(c));
            List<List<Cell>> rows = new ArrayList<>(byTop.values());
            if (grid(rows)) {
                // 칸이 바둑판처럼 맞으면 열마다 위에서 아래로 잇는다: 지급 예시 표의 "날짜 · 일 · 지급액" 짝이 지켜진다
                for (int j = 0; j < rows.get(0).size(); j++) {
                    final int column = j;
                    out.add("■ "
                            + String.join(
                                    " · ",
                                    rows.stream()
                                            .map(row -> row.get(column).text())
                                            .toList()));
                }
            } else {
                // 아니면 줄마다 칸을 | 로 잇는다
                rows.forEach(row -> out.add(
                        "■ " + String.join(" | ", row.stream().map(Cell::text).toList())));
            }
            return new Layout(out, new Carry(List.of(), null, edges(cells)));
        }

        // 행 제목: 둘째 열이 시작하는 곳보다 왼쪽에 있는 칸 (머리 칸과 본문 칸의 테두리가 조금 어긋나도 맞도록 가운데로 본다)
        double secondColumn = header.size() > 1 ? header.get(1).box().l() : bounds.r();
        List<Cell> labels = body.stream()
                .filter(c -> c.box().cx() < secondColumn - 2)
                .sorted(Comparator.comparingDouble(c -> c.box().t()))
                .toList();
        List<Box> rowSpans = new ArrayList<>();
        List<String> rowNames = new ArrayList<>();
        for (Cell l : labels) {
            rowSpans.add(l.box());
            rowNames.add(l.text());
        }
        String lastLabel = sameTable ? prev.lastRowLabel() : null;
        if (labels.isEmpty()) {
            // 앞 쪽에서 이어진 행: 행 제목 칸이 이 쪽에 없다
            rowSpans.add(bounds(body));
            rowNames.add(lastLabel == null ? null : lastLabel + " (이어서)");
        }

        List<Cell> placed = new ArrayList<>(labels);
        for (int i = 0; i < rowSpans.size(); i++) {
            Box span = rowSpans.get(i);
            if (rowNames.get(i) != null) {
                // 첫 열 제목도 남긴다: "■ 급부명: 암수술비"
                out.add("■ " + header.get(0).text() + ": " + rowNames.get(i));
            }
            List<Cell> inRow = body.stream()
                    .filter(c -> !labels.contains(c))
                    .filter(c -> c.box().t() >= span.t() - 2 && c.box().b() <= span.b() + 2)
                    .toList();
            List<Cell> columns = header.subList(1, header.size());
            for (Cell h : columns) {
                // 칸 가운데가 가장 가까운 열 (머리 칸과 본문 칸 테두리가 조금 어긋나도)
                List<Cell> inColumn = inRow.stream()
                        .filter(c -> nearest(columns, c.box().cx()) == h)
                        .sorted(Comparator.comparingDouble((Cell c) -> c.box().t())
                                .thenComparingDouble(c -> c.box().l()))
                        .toList();
                out.addAll(columnLines(h.text(), inColumn));
                placed.addAll(inColumn);
            }
        }
        // 어느 행·열에도 못 넣은 칸은 글이 사라지지 않게 끝에 그대로 둔다
        body.stream().filter(c -> !placed.contains(c)).forEach(c -> out.add("  " + c.text()));
        String last = rowNames.get(rowNames.size() - 1);
        last = last == null ? lastLabel : last.replace(" (이어서)", "");
        return new Layout(out, new Carry(header, last, edges(cells)));
    }

    /** 칸들의 세로 경계(왼쪽·오른쪽 x) */
    static List<Double> edges(List<Cell> cells) {
        return cells.stream()
                .flatMap(c -> java.util.stream.Stream.of(c.box().l(), c.box().r()))
                .map(x -> Math.round(x * 2) / 2.0)
                .distinct()
                .sorted()
                .toList();
    }

    /** 이 표의 세로 경계가 앞 표의 경계와 거의 모두(90%) 같은 자리인가: 쪽을 넘어 이어진 같은 표 */
    static boolean sameColumns(List<Cell> cells, List<Double> previous) {
        if (previous == null || previous.isEmpty()) {
            return false;
        }
        List<Double> mine = edges(cells);
        long matched = mine.stream()
                .filter(x -> previous.stream().anyMatch(p -> Math.abs(p - x) <= 3))
                .count();
        return matched >= mine.size() * 0.9;
    }

    /** 머리 줄 제목이 앞 표와 같은가 ("지 급 사 유" 처럼 띄어 쓴 것도 같게 본다) */
    static boolean sameTitles(List<Cell> top, List<Cell> previous) {
        List<String> mine = top.stream().map(c -> c.text().replace(" ", "")).toList();
        List<String> theirs =
                previous.stream().map(c -> c.text().replace(" ", "")).toList();
        return mine.equals(theirs);
    }

    /** 줄마다 칸 수가 같고 같은 열의 칸 가운데가 맞는가 (바둑판) */
    static boolean grid(List<List<Cell>> rows) {
        if (rows.size() < 2 || rows.get(0).size() < 2) {
            return false;
        }
        List<Cell> first = rows.get(0);
        for (List<Cell> row : rows) {
            if (row.size() != first.size()) {
                return false;
            }
            for (int j = 0; j < row.size(); j++) {
                if (Math.abs(row.get(j).box().cx() - first.get(j).box().cx()) > 10) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 한 행의 한 열 칸들. 칸이 하나면 "열 제목: 값". 여럿이면 안쪽 작은 표로 본다.
     *
     * <ul>
     *   <li>금액이 없는 첫 줄 아래에 금액 줄이 있으면 그 첫 줄을 안쪽 열 제목으로: "최초 500만원, 2회이후 150만원". 안쪽 첫 열이 이름이면
     *       "소액암 기타피부암 - 최초 150만원, …"
     *   <li>금액이 있는 줄은 "조건 → 금액"
     *   <li>그 밖의 여러 칸 줄은 " | " 로 잇는다
     * </ul>
     */
    static List<String> columnLines(String title, List<Cell> cells) {
        List<String> out = new ArrayList<>();
        String prefix = "  " + title + ": ";
        Map<Long, List<Cell>> byTop = new LinkedHashMap<>();
        for (Cell c : cells) {
            byTop.computeIfAbsent(Math.round(c.box().t() / 3), k -> new ArrayList<>())
                    .add(c);
        }
        List<List<Cell>> rows = new ArrayList<>(byTop.values());
        rows.forEach(row -> row.sort(Comparator.comparingDouble(c -> c.box().l())));

        // 안쪽 열 제목: 금액이 없는 여러 칸 줄이고, 그 아래에 금액이 있는 여러 칸 줄이 있어야 한다
        List<Cell> sub = null;
        for (int i = 0; i < rows.size() && sub == null; i++) {
            List<Cell> row = rows.get(i);
            if (row.size() >= 2 && row.stream().map(Cell::text).noneMatch(PdfTables::amount)) {
                boolean valuesBelow = rows.subList(i + 1, rows.size()).stream()
                        .anyMatch(
                                r -> r.size() >= 2 && r.stream().map(Cell::text).anyMatch(PdfTables::amount));
                if (valuesBelow) {
                    sub = row;
                }
            }
        }
        for (List<Cell> row : rows) {
            if (row == sub) {
                continue;
            }
            List<String> texts = row.stream().map(Cell::text).toList();
            boolean money = texts.stream().anyMatch(PdfTables::amount);
            if (row.size() == 1) {
                out.add(prefix + texts.get(0));
            } else if (sub != null && money) {
                out.add(prefix + paired(sub, row));
            } else if (money) {
                out.add(prefix + texts.get(0) + " → " + String.join(" ", texts.subList(1, texts.size())));
            } else {
                out.add(prefix + String.join(" | ", texts));
            }
        }
        return out;
    }

    /** 안쪽 열 제목과 값 줄을 짝짓는다: "최초 500만원, 2회이후 150만원" (첫 칸이 이름이면 "소액암 기타피부암 - …") */
    private static String paired(List<Cell> sub, List<Cell> row) {
        String label = null;
        List<String> parts = new ArrayList<>();
        for (Cell c : row) {
            Cell h = null;
            for (Cell s : sub) {
                if (s.box().l() - 2 <= c.box().cx() && c.box().cx() <= s.box().r() + 2) {
                    h = s;
                }
            }
            if (h == null) {
                parts.add(c.text());
            } else if (h == sub.get(0) && !amount(c.text())) {
                label = h.text() + " " + c.text();
            } else {
                parts.add(h.text() + " " + c.text());
            }
        }
        return (label == null ? "" : label + " - ") + String.join(", ", parts);
    }

    /** 머리 칸 글: "지 급 사 유" 처럼 한 글자씩 띄운 제목은 붙인다 */
    static String title(String text) {
        return text.matches("([^ ] )+[^ ]") ? text.replace(" ", "") : text;
    }

    /** 금액·비율 값인가 (원, 만원, %, 가입금액) */
    static boolean amount(String text) {
        return text.matches(".*([0-9][0-9,.]* *(만원|원|%)|가입금액).*");
    }

    /** x 가 들어 있는 열, 없으면 가장 가까운 열 */
    static Cell nearest(List<Cell> columns, double x) {
        Cell best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Cell h : columns) {
            double d = x < h.box().l()
                    ? h.box().l() - x
                    : x > h.box().r() ? x - h.box().r() : 0;
            if (d < bestDistance) {
                bestDistance = d;
                best = h;
            }
        }
        return best;
    }

    /**
     * 같은 표의 칸끼리 묶는다: 서로 닿거나 이어진 선들의 묶음(표 테두리)마다 그 안에 가운데가 있는 칸. 글 없는 칸이 끼어 있어도 선이
     * 이어져 있으면 한 표다. 칸 안에 따로 그린 작은 표는 그것을 감싸는 바깥 표에 넣는다
     */
    static List<List<Cell>> groups(List<Cell> cells, List<Seg> segs, double pageArea) {
        int n = segs.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (connected(segs.get(i), segs.get(j))) {
                    parent[find(parent, i)] = find(parent, j);
                }
            }
        }
        Map<Integer, double[]> regions = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            Seg s = segs.get(i);
            regions.merge(
                    find(parent, i), new double[] {s.x1(), s.y1(), s.x2(), s.y2()}, (a, b) -> new double[] {
                        Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[2], b[2]), Math.max(a[3], b[3])
                    });
        }
        Map<double[], List<Cell>> byRegion = new LinkedHashMap<>();
        List<Cell> loose = new ArrayList<>();
        for (Cell c : cells) {
            double[] region = null;
            for (double[] r : regions.values()) {
                Box b = new Box(r[0], r[1], r[2], r[3]);
                // 칸 안의 작은 표도 바깥 표에 속한다: 가장 큰 영역. 쪽 테두리처럼 쪽 대부분을 덮는 것은 표로 보지 않는다
                if (b.contains(c.box().cx(), (c.box().t() + c.box().b()) / 2)
                        && area(r) < pageArea * 0.6
                        && (region == null || area(r) > area(region))) {
                    region = r;
                }
            }
            if (region == null) {
                loose.add(c);
            } else {
                byRegion.computeIfAbsent(region, k -> new ArrayList<>()).add(c);
            }
        }
        List<List<Cell>> out = new ArrayList<>(byRegion.values());
        out.addAll(groups(loose));
        return out;
    }

    private static double area(double[] r) {
        return (r[2] - r[0]) * (r[3] - r[1]);
    }

    /** 두 선이 만나거나 닿는가 (가로·세로가 교차, 또는 같은 방향으로 이어짐) */
    static boolean connected(Seg a, Seg b) {
        double tol = 2;
        return a.x1() - tol <= b.x2() && b.x1() - tol <= a.x2() && a.y1() - tol <= b.y2() && b.y1() - tol <= a.y2();
    }

    /** 서로 닿는 칸끼리 한 표로 묶는다 */
    static List<List<Cell>> groups(List<Cell> cells) {
        int n = cells.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (cells.get(i).box().touches(cells.get(j).box())) {
                    parent[find(parent, i)] = find(parent, j);
                }
            }
        }
        Map<Integer, List<Cell>> byRoot = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            byRoot.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(cells.get(i));
        }
        return new ArrayList<>(byRoot.values());
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    static Box bounds(List<Cell> cells) {
        double l = Double.MAX_VALUE;
        double t = Double.MAX_VALUE;
        double r = -Double.MAX_VALUE;
        double b = -Double.MAX_VALUE;
        for (Cell c : cells) {
            l = Math.min(l, c.box().l());
            t = Math.min(t, c.box().t());
            r = Math.max(r, c.box().r());
            b = Math.max(b, c.box().b());
        }
        return new Box(l, t, r, b);
    }

    /** 점을 둘러싼 칸: 좌우 세로선과 위아래 가로선 중 가장 가까운 것. 네 변이 다 없으면 null */
    static Box box(double x, double y, List<Seg> segs) {
        double l = Double.NaN;
        double r = Double.NaN;
        double t = Double.NaN;
        double b = Double.NaN;
        for (Seg s : segs) {
            if (s.horizontal()) {
                if (s.x1() - 1 <= x && x <= s.x2() + 1) {
                    if (s.y1() <= y && (Double.isNaN(t) || s.y1() > t)) {
                        t = s.y1();
                    }
                    if (s.y1() >= y && (Double.isNaN(b) || s.y1() < b)) {
                        b = s.y1();
                    }
                }
            } else if (s.y1() - 1 <= y && y <= s.y2() + 1) {
                if (s.x1() <= x && (Double.isNaN(l) || s.x1() > l)) {
                    l = s.x1();
                }
                if (s.x1() >= x && (Double.isNaN(r) || s.x1() < r)) {
                    r = s.x1();
                }
            }
        }
        if (Double.isNaN(l) || Double.isNaN(r) || Double.isNaN(t) || Double.isNaN(b)) {
            return null;
        }
        return new Box(round(l), round(t), round(r), round(b));
    }

    private static double round(double v) {
        return Math.round(v * 2) / 2.0;
    }

    static double centerX(TextPosition p) {
        return p.getXDirAdj() + p.getWidthDirAdj() / 2;
    }

    static double centerY(TextPosition p) {
        return p.getYDirAdj() - p.getHeightDir() / 2;
    }

    /** 칸 글: 줄 순서대로 잇는다. 칸 안에서 줄이 바뀐 자리는 한글끼리면 붙이고 아니면 띄운다 */
    static String cellText(List<TextPosition> ps) {
        List<TextPosition> sorted = new ArrayList<>(ps);
        sorted.sort(Comparator.comparingLong((TextPosition p) -> Math.round(centerY(p) / 3))
                .thenComparingDouble(PdfTables::centerX));
        StringBuilder sb = new StringBuilder();
        TextPosition prev = null;
        for (TextPosition p : sorted) {
            String u = p.getUnicode();
            if (u == null || u.isBlank()) {
                continue;
            }
            if (prev != null) {
                boolean newLine = Math.abs(centerY(p) - centerY(prev)) > 3;
                double gap = centerX(p) - centerX(prev) - (p.getWidthDirAdj() + prev.getWidthDirAdj()) / 2;
                if (newLine) {
                    if (!(hangul(prev.getUnicode()) && hangul(u))) {
                        sb.append(' ');
                    }
                } else if (gap > Math.max(1.5, p.getWidthDirAdj() * 0.25)) {
                    sb.append(' ');
                }
            }
            sb.append(u);
            prev = p;
        }
        return sb.toString().replaceAll("\\s+", " ").strip();
    }

    private static boolean hangul(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        int c = s.codePointAt(s.length() - 1);
        return c >= 0xAC00 && c <= 0xD7A3;
    }

    /** 선 (위 원점 좌표). 가로선이면 y1 == y2, 세로선이면 x1 == x2 */
    record Seg(double x1, double y1, double x2, double y2) {
        boolean horizontal() {
            return Math.abs(y1 - y2) < EPS;
        }
    }

    /** 쪽의 가로·세로선을 모은다 (선, 가는 사각형, 사각형 테두리) */
    static final class Lines extends PDFGraphicsStreamEngine {
        final List<Seg> segs = new ArrayList<>();
        private final List<double[]> rects = new ArrayList<>();
        private final List<Point2D> path = new ArrayList<>();
        private final List<List<Point2D>> subpaths = new ArrayList<>();
        private final double height;

        Lines(PDPage page) {
            super(page);
            this.height = page.getCropBox().getHeight();
        }

        @Override
        public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
            rects.add(new double[] {
                Math.min(Math.min(p0.getX(), p1.getX()), Math.min(p2.getX(), p3.getX())),
                Math.min(Math.min(p0.getY(), p1.getY()), Math.min(p2.getY(), p3.getY())),
                Math.max(Math.max(p0.getX(), p1.getX()), Math.max(p2.getX(), p3.getX())),
                Math.max(Math.max(p0.getY(), p1.getY()), Math.max(p2.getY(), p3.getY()))
            });
        }

        @Override
        public void moveTo(float x, float y) {
            if (!path.isEmpty()) {
                subpaths.add(new ArrayList<>(path));
            }
            path.clear();
            path.add(getGraphicsState().getCurrentTransformationMatrix().transformPoint(x, y));
        }

        @Override
        public void lineTo(float x, float y) {
            path.add(getGraphicsState().getCurrentTransformationMatrix().transformPoint(x, y));
        }

        @Override
        public void strokePath() {
            flush(true);
        }

        @Override
        public void fillPath(int windingRule) {
            flush(false);
        }

        @Override
        public void fillAndStrokePath(int windingRule) {
            flush(true);
        }

        @Override
        public void endPath() {
            clear();
        }

        private void flush(boolean stroke) {
            if (!path.isEmpty()) {
                subpaths.add(new ArrayList<>(path));
            }
            for (List<Point2D> sp : subpaths) {
                for (int i = 0; i + 1 < sp.size(); i++) {
                    seg(
                            sp.get(i).getX(),
                            sp.get(i).getY(),
                            sp.get(i + 1).getX(),
                            sp.get(i + 1).getY());
                }
            }
            for (double[] r : rects) {
                double w = r[2] - r[0];
                double h = r[3] - r[1];
                if (w < 2.5 && h > 4) {
                    seg(r[0] + w / 2, r[1], r[0] + w / 2, r[3]);
                } else if (h < 2.5 && w > 4) {
                    seg(r[0], r[1] + h / 2, r[2], r[1] + h / 2);
                } else if (stroke || (w > 4 && h > 4)) {
                    seg(r[0], r[1], r[2], r[1]);
                    seg(r[0], r[3], r[2], r[3]);
                    seg(r[0], r[1], r[0], r[3]);
                    seg(r[2], r[1], r[2], r[3]);
                }
            }
            clear();
        }

        private void clear() {
            rects.clear();
            subpaths.clear();
            path.clear();
        }

        private void seg(double x1, double y1, double x2, double y2) {
            double ty1 = height - y1;
            double ty2 = height - y2;
            if (Math.abs(ty1 - ty2) < EPS && Math.abs(x2 - x1) > 3) {
                segs.add(new Seg(Math.min(x1, x2), ty1, Math.max(x1, x2), ty1));
            } else if (Math.abs(x1 - x2) < EPS && Math.abs(ty2 - ty1) > 3) {
                segs.add(new Seg(x1, Math.min(ty1, ty2), x1, Math.max(ty1, ty2)));
            }
        }

        @Override
        public void closePath() {}

        @Override
        public void drawImage(PDImage pdImage) {}

        @Override
        public void clip(int windingRule) {}

        @Override
        public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {}

        @Override
        public Point2D getCurrentPoint() {
            return new Point2D.Float();
        }

        @Override
        public void shadingFill(COSName shadingName) {}
    }

    /** 쪽의 글자 위치를 모은다 */
    static final class Chars extends PDFTextStripper {
        final List<TextPosition> chars = new ArrayList<>();

        Chars() {
            setSortByPosition(true);
        }

        @Override
        protected void writeString(String text, List<TextPosition> positions) {
            for (TextPosition p : positions) {
                if (p.getUnicode() != null && !p.getUnicode().isBlank()) {
                    chars.add(p);
                }
            }
        }
    }
}
