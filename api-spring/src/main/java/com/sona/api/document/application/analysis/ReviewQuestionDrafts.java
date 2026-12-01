package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Draft;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient.Content;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesClient.Request;
import com.sona.api.global.openai.ResponsesClient.Text;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

final class ReviewQuestionDrafts {
    private final QuestionDraftOutput output;
    private final QuestionLimits limits;
    private final boolean compactInput;
    private final String instructions = AnalysisPrompt.read("review_question_drafts_v12.md");
    private final String compactInstructions;

    ReviewQuestionDrafts(ObjectMapper mapper, QuestionLimits limits, boolean compactInput) {
        this.output = new QuestionDraftOutput(mapper);
        this.limits = limits;
        this.compactInput = compactInput;
        this.compactInstructions = compactInput ? AnalysisPrompt.read("review_question_terms_context_v1.md") : "";
    }

    Request request(
            String model,
            Duration timeout,
            ReviewPdfDocuments documents,
            ProductAnalysis analysis,
            DisputeCitationSources caseSources,
            DraftCitationSources sources) {
        String product = analysis == null
                ? "{}"
                : "productType=%s; characteristics=%s; majorCoverages=%s; conditions=%s; searchCandidates=%s"
                        .formatted(
                                analysis.productType(),
                                analysis.characteristics(),
                                analysis.majorCoverages(),
                                analysis.contractConditions(),
                                analysis.searchTermCandidates());
        String context =
                "Storage ceilings after verification: CASE_BASED %d, MISUNDERSTANDING %d, total %d. Generate the caseBasedQuestions and misunderstandingQuestions arrays independently before verification.\nProduct analysis: %s\nRetrieved dispute evidence (may be empty):\n%s"
                        .formatted(
                                limits.caseBased(),
                                limits.misunderstanding(),
                                limits.total(),
                                product,
                                caseSources.catalog());
        String text = context + sources.catalog();
        String selectedTerms = compactInput
                ? QuestionTermsContext.select(
                        sources.termsPages(),
                        sources.guidePages(),
                        analysis == null ? List.of() : analysis.searchTermCandidates())
                : "";
        var content = selectedTerms.isEmpty()
                ? List.<Content>of(new Text(text), documents.terms(), documents.productGuide())
                : List.<Content>of(new Text(text + selectedTerms), documents.productGuide());
        return new Request(
                model,
                selectedTerms.isEmpty() ? instructions : instructions + "\n\n" + compactInstructions,
                content,
                "review_question_drafts",
                output.schema(),
                timeout);
    }

    DraftCitationSources readCitationSources(ReviewPdfDocuments documents, Runnable checkDeadline) throws IOException {
        return new DraftCitationSources(
                pages(documents.terms(), checkDeadline), pages(documents.productGuide(), checkDeadline));
    }

    List<Draft> validate(String payload, ReviewPdfDocuments documents, Runnable checkDeadline) throws IOException {
        return validate(
                payload,
                new DisputeCitationSources(List.of()),
                readCitationSources(documents, checkDeadline),
                checkDeadline);
    }

    List<Draft> validate(
            String payload, DisputeCitationSources caseSources, DraftCitationSources sources, Runnable checkDeadline) {
        List<String> termsPages = sources.termsPages();
        List<String> guidePages = sources.guidePages();

        checkDeadline.run();
        var policy = new PolicyEvidenceVerifier(termsPages);
        var guide = new PdfTextIndex(guidePages);
        UnaryOperator<Quote> verifyGuide = quote -> {
            var source = sources.guideQuote(quote);
            if (source != quote) {
                return source;
            }
            var excerpt = guide.locate(quote.text(), quote.startPage(), quote.endPage(), (start, end) -> true);
            return PolicyEvidenceVerifier.verifiedSourceQuote(guide, guide.containingLines(excerpt));
        };
        return output.parse(
                payload, limits, termsPages.size(), guidePages.size(), caseSources, checkDeadline, draft -> {
                    var terms = verifyEvidence(
                            "TERMS_QUOTE_MISMATCH",
                            () -> draft.termsEvidence().stream()
                                    .map(sources::termsEvidence)
                                    .map(policy::verify)
                                    .distinct()
                                    .toList());
                    var guideQuotes = verifyEvidence(
                            "PRODUCT_GUIDE_QUOTE_MISMATCH",
                            () -> draft.productGuideEvidence().stream()
                                    .map(verifyGuide)
                                    .distinct()
                                    .toList());
                    return new Draft(
                            draft.sourceType(),
                            draft.text(),
                            draft.generationReason(),
                            draft.options(),
                            draft.caseEvidence(),
                            terms,
                            guideQuotes);
                });
    }

    private <T> T verifyEvidence(String reason, Supplier<T> verify) {
        try {
            return verify.get();
        } catch (BusinessException failure) {
            if (failure.getErrorCode() != ErrorCode.AI_CALL_FAILED || failure.getDetails() != null) {
                throw failure;
            }
            throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", reason));
        }
    }

    private List<String> pages(Pdf original, Runnable checkDeadline) throws IOException {
        checkDeadline.run();
        try (var pdf = AnalysisPdf.open(original)) {
            return pdf.readPages(checkDeadline);
        }
    }
}
