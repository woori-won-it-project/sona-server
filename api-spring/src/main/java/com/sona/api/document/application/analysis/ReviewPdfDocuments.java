package com.sona.api.document.application.analysis;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.global.openai.ResponsesClient.Content;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import java.io.IOException;
import java.util.List;

record ReviewPdfDocuments(Pdf terms, Pdf productGuide) {
    static ReviewPdfDocuments read(DocumentStorage storage, String termsKey, String guideKey, Runnable checkDeadline)
            throws IOException {
        return new ReviewPdfDocuments(
                readOriginal(storage, termsKey, "terms.pdf", checkDeadline),
                readOriginal(storage, guideKey, "product-guide.pdf", checkDeadline));
    }

    private static Pdf readOriginal(DocumentStorage storage, String key, String name, Runnable checkDeadline)
            throws IOException {
        try (var pdf = AnalysisPdf.open(storage, key, checkDeadline)) {
            checkDeadline.run();
            return pdf.original(name);
        }
    }

    List<Content> originals() {
        return List.of(terms, productGuide);
    }
}
