package com.sona.api.document.application.analysis;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDPageLabelRange;
import org.apache.pdfbox.pdmodel.common.PDPageLabels;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

final class PdfFixture {
    private PdfFixture() {}

    static byte[] pdf(String... pages) throws IOException {
        try (var pdf = new PDDocument();
                var bytes = new ByteArrayOutputStream()) {
            var labels = new PDPageLabels(pdf);
            var labelsFrom50 = new PDPageLabelRange();
            labelsFrom50.setStyle(PDPageLabelRange.STYLE_DECIMAL);
            labelsFrom50.setStart(50);
            labels.setLabelItem(0, labelsFrom50);
            pdf.getDocumentCatalog().setPageLabels(labels);
            for (String text : pages) {
                var page = new PDPage();
                pdf.addPage(page);
                if (!text.isEmpty()) {
                    try (var content = new PDPageContentStream(pdf, page)) {
                        content.beginText();
                        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                        content.setLeading(15);
                        content.newLineAtOffset(60, 700);
                        for (String line : text.split("\n")) {
                            content.showText(line);
                            content.newLine();
                        }
                        content.endText();
                    }
                }
            }
            pdf.save(bytes);
            return bytes.toByteArray();
        }
    }
}
