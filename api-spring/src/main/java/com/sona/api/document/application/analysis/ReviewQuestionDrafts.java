package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeHit;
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
import java.util.stream.Collectors;

final class ReviewQuestionDrafts {
    private static final int MAX_CASE_CONTEXT_LENGTH = 600;

    private final QuestionDraftOutput output;
    private final QuestionLimits limits;
    private final String instructions = AnalysisPrompt.read("review_question_drafts_v10.md");

    ReviewQuestionDrafts(ObjectMapper mapper, QuestionLimits limits) {
        this.output = new QuestionDraftOutput(mapper);
        this.limits = limits;
    }

    Request request(
            String model,
            Duration timeout,
            ReviewPdfDocuments documents,
            ProductAnalysis analysis,
            List<DisputeHit> hits,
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
        String cases = hits.stream()
                .map(hit -> "caseKey=%s; chunkId=%d; title=%s; text=%s%s"
                        .formatted(
                                hit.caseKey(), hit.bestChunkId(), hit.title(), hit.bestChunkText(), caseContext(hit)))
                .collect(Collectors.joining("\n\n"));
        String context =
                "Storage ceilings after verification: CASE_BASED %d, MISUNDERSTANDING %d, total %d. Return up to 12 candidates and up to 9 per type before verification.\nProduct analysis: %s\nRetrieved dispute evidence (may be empty):\n%s"
                        .formatted(limits.caseBased(), limits.misunderstanding(), limits.total(), product, cases);
        return new Request(
                model,
                instructions,
                List.<Content>of(new Text(context + sources.catalog()), documents.terms(), documents.productGuide()),
                "review_question_drafts",
                output.schema(),
                timeout);
    }

    private String caseContext(DisputeHit hit) {
        var context = new StringBuilder();
        appendCaseContext(context, "complaint", hit.complaint());
        appendCaseContext(context, "disputeIssue", hit.disputeIssue());
        appendCaseContext(context, "decisionReason", hit.decisionReason());
        return context.toString();
    }

    private void appendCaseContext(StringBuilder context, String label, String value) {
        if (value != null && !value.isBlank()) {
            context.append("\n")
                    .append(label)
                    .append(": ")
                    .append(
                            value,
                            0,
                            value.offsetByCodePoints(
                                    0, Math.min(MAX_CASE_CONTEXT_LENGTH, value.codePointCount(0, value.length()))));
        }
    }

    DraftCitationSources readCitationSources(ReviewPdfDocuments documents, Runnable checkDeadline) throws IOException {
        return new DraftCitationSources(
                pages(documents.terms(), checkDeadline), pages(documents.productGuide(), checkDeadline));
    }

    List<Draft> validate(String payload, ReviewPdfDocuments documents, Runnable checkDeadline) throws IOException {
        return validate(payload, List.of(), readCitationSources(documents, checkDeadline), checkDeadline);
    }

    List<Draft> validate(String payload, List<DisputeHit> hits, DraftCitationSources sources, Runnable checkDeadline) {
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
        return output.parse(payload, limits, termsPages.size(), guidePages.size(), checkDeadline, draft -> {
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
            var withVerifiedQuotes = new Draft(
                    draft.sourceType(),
                    draft.text(),
                    draft.generationReason(),
                    draft.options(),
                    draft.caseEvidence(),
                    terms,
                    guideQuotes);
            return verifyEvidence(
                    "DISPUTE_QUOTE_MISMATCH",
                    () -> output.verifyCaseEvidence(List.of(withVerifiedQuotes), hits)
                            .getFirst());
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
