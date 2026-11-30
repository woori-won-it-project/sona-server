package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.QuestionDraftOutputTest.DRAFT;
import static com.sona.api.document.application.analysis.QuestionDraftOutputTest.wrap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesClient.Text;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class ReviewQuestionDraftsTest {
    private final ReviewQuestionDrafts drafts = new ReviewQuestionDrafts(new ObjectMapper(), QuestionLimits.DEFAULT);

    @Test
    void preparesTheSecondOriginalFileRequestAndValidatesTheStubResponse() throws Exception {
        var documents = documents();
        var request = drafts.request("stub-model", Duration.ofSeconds(2), documents);
        ResponsesClient stub = second -> {
            assertThat(second.schemaName()).isEqualTo("review_question_drafts");
            assertThat(second.content()).hasSize(3);
            assertThat(((Text) second.content().get(0)).text())
                    .contains("10", "5", "15", "Retrieved dispute evidence")
                    .doesNotContain("Cases are unavailable");
            assertThat(((Pdf) second.content().get(1)).bytes())
                    .isEqualTo(documents.terms().bytes());
            assertThat(((Pdf) second.content().get(2)).bytes())
                    .isEqualTo(documents.productGuide().bytes());
            return new Completed(wrap(DRAFT));
        };
        var result = drafts.validate(((Completed) stub.respond(request)).json(), documents, () -> {});
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().generationReason()).isEqualTo("Potential confusion");
        assertThat(result.getFirst().termsEvidence().getFirst().quote().text()).isEqualTo("1. Proof required.");
        var guide = result.getFirst().productGuideEvidence().getFirst();
        assertThat(guide.text()).isEqualTo("Pay after proof.");
        assertThat(guide.startPage()).isEqualTo(2);
    }

    @Test
    void rejectsMissingCaseContractAndUnverifiableQuotes() throws Exception {
        var documents = documents();
        for (String invalid : new String[] {
            DRAFT.replace("MISUNDERSTANDING", "CASE_BASED"), DRAFT.replace("Pay after proof.", "Pay before proof.")
        }) {
            assertThatThrownBy(() -> drafts.validate(wrap(invalid), documents, () -> {}))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void findsExactGuideExcerptOnItsPhysicalPage() throws Exception {
        var original = documents();
        var withGuide = new ReviewPdfDocuments(
                original.terms(),
                new Pdf("product-guide.pdf", PdfFixture.pdf("Cover", "Coverage: Pay after proof. Read the terms.")));
        var reported = DRAFT.replace(
                "\"text\":\"Pay after proof.\",\"startPage\":2,\"endPage\":2",
                "\"text\":\"Pay after proof.\",\"startPage\":1,\"endPage\":1");
        var guide = drafts.validate(wrap(reported), withGuide, () -> {})
                .getFirst()
                .productGuideEvidence()
                .getFirst();
        assertThat(guide.startPage()).isEqualTo(2);
        assertThat(guide.endPage()).isEqualTo(2);
        assertThat(guide.text()).isEqualTo("Coverage: Pay after proof. Read the terms.");
    }

    @Test
    void keepsOnlyQuestionsWithVerifiedEvidence() throws Exception {
        var invalid =
                DRAFT.replace("Can I claim?", "Is proof needed?").replace("Pay after proof.", "Pay before proof.");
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
                new Pdf("terms.pdf", PdfFixture.pdf("Cover", "Article 1 (Payment)\n1. Proof required.")),
                new Pdf("product-guide.pdf", PdfFixture.pdf("Cover", "Pay after proof.\n- 7 -")));
    }
}
