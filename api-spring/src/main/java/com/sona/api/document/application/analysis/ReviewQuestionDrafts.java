package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.AnalysisJson.invalid;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Draft;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.document.application.analysis.QuestionDraftOutput.SourceType;
import com.sona.api.global.openai.ResponsesClient.Content;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesClient.Request;
import com.sona.api.global.openai.ResponsesClient.Text;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;

final class ReviewQuestionDrafts {
    private final QuestionDraftOutput output;
    private final QuestionLimits limits;
    private final String instructions = AnalysisPrompt.read("review_question_drafts_v1.md");

    ReviewQuestionDrafts(ObjectMapper mapper, QuestionLimits limits) {
        this.output = new QuestionDraftOutput(mapper);
        this.limits = limits;
    }

    Request request(String model, Duration timeout, ReviewPdfDocuments documents) {
        String context = "Cases are unavailable. Configured ceilings: CASE_BASED %d, MISUNDERSTANDING %d, total %d."
                .formatted(limits.caseBased(), limits.misunderstanding(), limits.total());
        return new Request(
                model,
                instructions,
                List.<Content>of(new Text(context), documents.terms(), documents.productGuide()),
                "review_question_drafts",
                output.schema(),
                timeout);
    }

    List<Draft> validate(String payload, ReviewPdfDocuments documents, Runnable checkDeadline) throws IOException {
        List<String> termsPages = pages(documents.terms(), checkDeadline);
        List<String> guidePages = pages(documents.productGuide(), checkDeadline);
        var drafts = output.parse(payload, limits, termsPages.size(), guidePages.size());
        if (drafts.stream().anyMatch(draft -> draft.sourceType() == SourceType.CASE_BASED)) {
            throw invalid();
        }
        checkDeadline.run();
        var policy = new PolicyEvidenceVerifier(termsPages);
        var guide = new PdfTextIndex(guidePages);
        UnaryOperator<Quote> verifyGuide = quote -> PolicyEvidenceVerifier.verifiedQuote(
                guidePages,
                quote,
                guide.find(
                        PdfTextIndex.compact(quote.text()),
                        quote.startPage(),
                        quote.endPage(),
                        guide::coversWholeLines));
        var verified = drafts.stream()
                .map(draft -> {
                    checkDeadline.run();
                    return new Draft(
                            draft.sourceType(),
                            draft.text(),
                            draft.generationReason(),
                            draft.termsEvidence().stream()
                                    .map(policy::verify)
                                    .distinct()
                                    .toList(),
                            draft.productGuideEvidence().stream()
                                    .map(verifyGuide)
                                    .distinct()
                                    .toList());
                })
                .toList();
        checkDeadline.run();
        return verified;
    }

    private List<String> pages(Pdf original, Runnable checkDeadline) throws IOException {
        checkDeadline.run();
        try (var pdf = AnalysisPdf.open(original)) {
            return pdf.readPages(checkDeadline);
        }
    }
}
