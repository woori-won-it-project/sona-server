package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.QuestionDraftOutputTest.DRAFT;
import static com.sona.api.document.application.analysis.QuestionDraftOutputTest.wrap;
import static com.sona.api.document.application.analysis.QuestionDraftOutputTest.wrapCases;
import static com.sona.api.document.application.analysis.QuestionDraftOutputTest.wrapGroups;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.dispute.search.DocKind;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesClient.Text;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewQuestionDraftsTest {
    private final ReviewQuestionDrafts drafts =
            new ReviewQuestionDrafts(new ObjectMapper(), QuestionLimits.DEFAULT, false);

    @Test
    void preparesTheSecondOriginalFileRequestAndValidatesTheStubResponse() throws Exception {
        var documents = documents();
        var hit = new DisputeHit(
                7,
                "C7",
                DocKind.CASE,
                "Denied claim",
                null,
                0.8,
                8,
                "Actual case excerpt.\nThe applicant omitted the notice.",
                null,
                "Thought proof was optional.",
                "Proof requirement",
                "Proof was required.",
                null);
        var caseSources = new DisputeCitationSources(List.of(hit));
        var citationSources = drafts.readCitationSources(documents, () -> {});
        var caseDraft = DRAFT.replace("\"caseEvidence\":[]", "\"caseEvidence\":[{\"excerptId\":\"E2\"}]");
        var request =
                drafts.request("stub-model", Duration.ofSeconds(2), documents, null, caseSources, citationSources);
        ResponsesClient stub = second -> {
            assertThat(second.schemaName()).isEqualTo("review_question_drafts");
            assertThat(second.content()).hasSize(3);
            assertThat(((Text) second.content().get(0)).text())
                    .contains(
                            "10",
                            "5",
                            "15",
                            "Retrieved dispute evidence",
                            "caseKey=C7",
                            "E1 | Actual case excerpt.",
                            "E2 | The applicant omitted the notice.",
                            "complaint: Thought proof was optional.",
                            "decisionReason: Proof was required.",
                            "Exact citation catalog");
            assertThat(((Pdf) second.content().get(1)).bytes())
                    .isEqualTo(documents.terms().bytes());
            assertThat(((Pdf) second.content().get(2)).bytes())
                    .isEqualTo(documents.productGuide().bytes());
            assertThat(second.schema().path("properties").has("caseBasedQuestions"))
                    .isTrue();
            assertThat(second.schema().path("properties").has("misunderstandingQuestions"))
                    .isTrue();
            return new Completed(
                    wrapGroups(caseDraft, DRAFT + "," + DRAFT.replace("Can I claim?", "When can I claim?")));
        };
        var result =
                drafts.validate(((Completed) stub.respond(request)).json(), caseSources, citationSources, () -> {});
        assertThat(result)
                .extracting(QuestionDraftOutput.Draft::sourceType)
                .containsExactly(
                        QuestionDraftOutput.SourceType.CASE_BASED, QuestionDraftOutput.SourceType.MISUNDERSTANDING);
        assertThat(result.getFirst().caseEvidence())
                .containsExactly(new QuestionDraftOutput.CaseEvidence("C7", "The applicant omitted the notice.", 8L));
        assertThatThrownBy(() -> drafts.validate(
                        wrapCases(caseDraft.replace("E2", "E999")), caseSources, citationSources, () -> {}))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails())
                                .containsEntry("rejected", java.util.Map.of("DISPUTE_EXCERPT_ID_UNKNOWN", 1)));

        assertThat(result.getFirst().generationReason()).isEqualTo("Potential confusion");
        assertThat(result.getFirst().termsEvidence().getFirst().quote().text()).isEqualTo("1. Pay in 30% after proof.");
        var guide = result.getFirst().productGuideEvidence().getFirst();
        assertThat(guide.text()).isEqualTo("Pay after proof.");
        assertThat(guide.startPage()).isEqualTo(2);
    }

    @Test
    void usesTextWithOriginalPageNumbersForCompactGeneration() throws Exception {
        var compact = new ReviewQuestionDrafts(new ObjectMapper(), QuestionLimits.DEFAULT, true);
        var documents = documents();
        var sources = new DraftCitationSources(
                List.of("Terms introduction.", "Claim requires proof.", "Exceptions apply.", "Unrelated appendix."),
                List.of("Pay after proof."));
        var request = compact.request(
                "stub-model", Duration.ofSeconds(2), documents, null, new DisputeCitationSources(List.of()), sources);

        assertThat(request.content()).hasSize(2);
        assertThat(((Text) request.content().getFirst()).text())
                .contains(
                        "[TERMS PDF physical page 2]\nClaim requires proof.",
                        "[TERMS PDF physical page 3]\nExceptions apply.")
                .doesNotContain("Unrelated appendix.");
        assertThat(((Pdf) request.content().getLast()).bytes())
                .isEqualTo(documents.productGuide().bytes());
        assertThat(request.instructions()).contains("1-based");
        var unrelated = new DraftCitationSources(List.of("Cover", "Claims"), List.of("Nothing in common."));
        var fallback = compact.request(
                "stub-model", Duration.ofSeconds(2), documents, null, new DisputeCitationSources(List.of()), unrelated);
        assertThat(fallback.content()).hasSize(3);
    }

    @Test
    void rejectsMissingCaseContractAndUnverifiableQuotes() throws Exception {
        var documents = documents();
        assertThatThrownBy(() -> drafts.validate(wrapCases(DRAFT), documents, () -> {}))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> drafts.validate(wrap(DRAFT.replace("G2", "Pay after proof.")), documents, () -> {}))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void acceptsAnAppendixAsTheMainEvidenceAndUsesItsOriginalPage() throws Exception {
        var documents = new ReviewPdfDocuments(
                new Pdf("terms.pdf", PdfFixture.pdf("Cover", "Appendix 1 (Refund)\nEligible claims receive 30%.")),
                new Pdf("guide.pdf", PdfFixture.pdf("Cover", "Eligible claims receive 30%.")));
        var result = drafts.validate(wrap(DRAFT.replace("\"value\":\"1\"", "\"value\":\"30\"")), documents, () -> {})
                .getFirst();
        assertThat(result.termsEvidence())
                .containsExactly(new QuestionDraftOutput.TermsEvidence(
                        "Appendix1",
                        "Refund",
                        null,
                        null,
                        QuestionDraftOutput.Kind.MAIN,
                        new QuestionDraftOutput.Quote("Eligible claims receive 30%.", 2, 2)));
    }

    @Test
    void resolvesTheSelectedOccurrenceOfDuplicateTermsOnTheSamePage() throws Exception {
        var documents = new ReviewPdfDocuments(
                new Pdf("terms.pdf", PdfFixture.pdf("Cover", """
                        Article 1 (First)
                        1. Pay in 30% after proof.
                        Article 2 (Second)
                        1. Pay in 30% after proof.
                        """)), documents().productGuide());
        var evidence = drafts.validate(wrap(DRAFT.replace("T1", "T2")), documents, () -> {})
                .getFirst()
                .termsEvidence()
                .getFirst();
        assertThat(evidence.number()).isEqualTo("Article2");
        assertThat(evidence.title()).isEqualTo("Second");
        assertThat(evidence.quote().startPage()).isEqualTo(2);
    }

    @Test
    void resolvesCitationIdsToOriginalTextAndPhysicalPages() throws Exception {
        var documents = new ReviewPdfDocuments(
                new Pdf("terms.pdf", PdfFixture.pdf("Cover", "Article 1 (Payment)\n1. Pay in 30% after proof.")),
                new Pdf("product-guide.pdf", PdfFixture.pdf("Cover", "Standard refund:\nWithin 30 days.")));
        var draft = DRAFT;
        var result = drafts.validate(wrap(draft), documents, () -> {}).getFirst();
        assertThat(result.termsEvidence().getFirst().quote().text()).isEqualTo("1. Pay in 30% after proof.");
        assertThat(result.productGuideEvidence().getFirst().text()).isEqualTo("Standard refund:\nWithin 30 days.");
        assertThat(result.productGuideEvidence().getFirst().startPage()).isEqualTo(2);
        assertThatThrownBy(() -> drafts.validate(wrap(draft.replace("G2", "G99")), documents, () -> {}))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void keepsOnlyQuestionsWithVerifiedEvidence() throws Exception {
        var invalid = DRAFT.replace("Can I claim?", "Is proof needed?").replace("G2", "G99");
        var result = drafts.validate(wrap(invalid, DRAFT), documents(), () -> {});
        assertThat(result).extracting(QuestionDraftOutput.Draft::text).containsExactly("Can I claim?");
    }

    @Test
    void cannotProduceVerifiedEvidenceFromAnImageOrBlankTermsDocument() throws Exception {
        var documents = new ReviewPdfDocuments(
                new Pdf("terms.pdf", PdfFixture.pdf("")), documents().productGuide());
        assertThatThrownBy(() -> drafts.validate(wrap(DRAFT), documents, () -> {}))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails()).containsEntry("reason", "TEXT_PDF_REQUIRED"));
    }

    private ReviewPdfDocuments documents() throws Exception {
        return new ReviewPdfDocuments(
                new Pdf("terms.pdf", PdfFixture.pdf("Cover", "Article 1 (Payment)\n1. Pay in 30% after proof.")),
                new Pdf("product-guide.pdf", PdfFixture.pdf("Cover", "Pay after proof.")));
    }
}
