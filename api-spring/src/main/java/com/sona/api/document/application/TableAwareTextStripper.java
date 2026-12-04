package com.sona.api.document.application;

import java.io.IOException;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

/**
 * 표를 알아보는 글 뽑기. 쪽마다 {@link PdfTables} 로 선 그은 표를 찾고, 표 안 글자는 버린 뒤 그 표를 처음 만난 자리에 읽기용 줄
 * ("■ 행 제목", "  열 제목: 값")을 한 번 쓴다. 표 밖 글자는 원래 순서 그대로 둔다. 페르소나 읽기 글({@link GuidePdfText})과 문항
 * 생성 글(AnalysisPdf)이 같이 쓴다.
 */
public abstract class TableAwareTextStripper extends PDFTextStripper {

    private PdfTables.Page tables = PdfTables.Page.EMPTY;
    private PdfTables.Carry carry;

    protected TableAwareTextStripper() {
        super();
    }

    @Override
    protected void startPage(PDPage page) throws IOException {
        super.startPage(page);
        tables = PdfTables.detect(document, page, getCurrentPageNo(), carry);
        carry = tables.carry();
    }

    @Override
    protected void writeString(String text, List<TextPosition> positions) throws IOException {
        if (tables.isEmpty()) {
            super.writeString(text, positions);
            return;
        }
        StringBuilder outside = new StringBuilder();
        boolean touched = false;
        for (TextPosition p : positions) {
            PdfTables.Table table = tables.tableAt(p);
            if (table == null) {
                outside.append(p.getUnicode());
                continue;
            }
            touched = true;
            if (tables.firstVisit(table)) {
                if (!outside.isEmpty()) {
                    super.writeString(outside.toString());
                    outside.setLength(0);
                }
                writeTable(table);
            }
        }
        if (!touched) {
            super.writeString(text, positions);
        } else if (!outside.isEmpty()) {
            super.writeString(outside.toString());
        }
    }

    private void writeTable(PdfTables.Table table) throws IOException {
        writeLineSeparator();
        for (String line : table.lines()) {
            super.writeString(line);
            writeLineSeparator();
        }
    }
}
