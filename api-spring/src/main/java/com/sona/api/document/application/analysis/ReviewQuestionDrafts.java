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

final class ReviewQuestionDrafts {

    private final QuestionDraftOutput output;
    private final QuestionLimits limits;
    private final String instructions = AnalysisPrompt.read("review_question_drafts_v7.md");

    ReviewQuestionDrafts(ObjectMapper mapper, QuestionLimits limits) {
        this.output = new QuestionDraftOutput(mapper);
        this.limits = limits;
    }

    Request request(String model, Duration timeout, ReviewPdfDocuments documents) {
        return request(model, timeout, documents, null, List.of());
    }

    Request request(
            String model,
            Duration timeout,
            ReviewPdfDocuments documents,
            ProductAnalysis analysis,
            List<DisputeHit> hits) {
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
                .map(hit -> "caseKey=%s; chunkId=%d; score=%.4f; title=%s; text=%s"
                        .formatted(hit.caseKey(), hit.bestChunkId(), hit.score(), hit.title(), hit.bestChunkText()))
                .collect(java.util.stream.Collectors.joining("\n"));
        String context =
                "Storage ceilings after verification: CASE_BASED %d, MISUNDERSTANDING %d, total %d. Return up to 12 candidates and up to 9 per type before verification.\nProduct analysis: %s\nRetrieved dispute evidence (may be empty):\n%s"
                        .formatted(limits.caseBased(), limits.misunderstanding(), limits.total(), product, cases);
        return new Request(
                model,
                instructions,
                List.<Content>of(new Text(context), documents.terms(), documents.productGuide()),
                "review_question_drafts",
                output.schema(),
                timeout);
    }

    List<Draft> validate(String payload, ReviewPdfDocuments documents, Runnable checkDeadline) throws IOException {
        return validate(payload, documents, List.of(), checkDeadline);
    }

    List<Draft> validate(String payload, ReviewPdfDocuments documents, List<DisputeHit> hits, Runnable checkDeadline)
            throws IOException {
        List<String> termsPages = pages(documents.terms(), checkDeadline);
        List<String> guidePages = pages(documents.productGuide(), checkDeadline);

        checkDeadline.run();
        var policy = new PolicyEvidenceVerifier(termsPages);
        var guide = new PdfTextIndex(guidePages);
        UnaryOperator<Quote> verifyGuide = quote -> {
            var excerpt = guide.locate(quote.text(), quote.startPage(), quote.endPage(), (start, end) -> true);
            return PolicyEvidenceVerifier.verifiedSourceQuote(guide, guide.containingLines(excerpt));
        };
        return output.parse(payload, limits, termsPages.size(), guidePages.size(), checkDeadline, draft -> {
            var terms = verifyEvidence(
                    "TERMS_QUOTE_MISMATCH",
                    () -> draft.termsEvidence().stream()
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
