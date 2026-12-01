package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.QuestionDraftOutputTest.DRAFT;
import static com.sona.api.document.application.analysis.QuestionDraftOutputTest.wrap;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesClient.Text;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DraftCitationSourcesTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void selectsOriginalContextFromLatePagesWithinBothCatalogBudgets(boolean compact) throws Exception {
        String earlyPage = ("Early coverage pays 30% only after all documents are filed.\n").repeat(12);
        String lateTerms = "Article 2 (Late refund)\nLate refund for written claims:\nWithin 40% of the premium.";
        String lateGuide = "Late refund for written claims:\nWithin 40% of the premium.";
        String[] pages = Stream.concat(
                        Stream.of("Article 1 (Early coverage)\n" + earlyPage),
                        Stream.concat(Stream.generate(() -> earlyPage).limit(48), Stream.of(lateTerms)))
                .toArray(String[]::new);
        var documents = new ReviewPdfDocuments(
                new Pdf("terms.pdf", PdfFixture.pdf(pages)),
                new Pdf(
                        "guide.pdf",
                        PdfFixture.pdf(
                                Stream.concat(Stream.generate(() -> earlyPage).limit(49), Stream.of(lateGuide))
                                        .toArray(String[]::new))));
        var drafts = new ReviewQuestionDrafts(new ObjectMapper(), QuestionLimits.DEFAULT, compact);
        var sources = drafts.readCitationSources(documents, () -> {});
        var cases = new DisputeCitationSources(List.of());
        var request = drafts.request("stub", Duration.ofSeconds(2), documents, null, cases, sources);
        assertThat(request.content()).hasSize(compact ? 2 : 3);
        var fields = request.schema().at("/properties/caseBasedQuestions/items/properties");
        assertThat(fields.at("/termsEvidence/items/properties").fieldNames())
                .toIterable()
                .containsExactlyInAnyOrder("excerptId", "kind");
        assertThat(fields.at("/productGuideEvidence/items/properties").fieldNames())
                .toIterable()
                .containsExactly("excerptId");
        assertThat(fields.at("/caseEvidence/items/properties").fieldNames())
                .toIterable()
                .containsExactly("excerptId");

        String catalog = sources.catalog();
        int termsStart = catalog.indexOf("\nTERMS\n") + "\nTERMS\n".length();
        int guideHeader = catalog.indexOf("PRODUCT_GUIDE\n", termsStart);
        assertThat(guideHeader - termsStart).isLessThanOrEqualTo(26_000);
        assertThat(catalog.length() - guideHeader - "PRODUCT_GUIDE\n".length()).isLessThanOrEqualTo(24_000);
        String termsId = idForLatePage(catalog, "T");
        String guideId = idForLatePage(catalog, "G");
        assertThat(((Text) request.content().getFirst()).text()).contains(termsId, guideId);

        String payload = wrap(
                DRAFT.replace("T1", termsId).replace("G2", guideId).replace("\"value\":\"1\"", "\"value\":\"40\""));
        var accepted = drafts.validate(payload, cases, sources, () -> {}).getFirst();
        var terms = accepted.termsEvidence().getFirst();
        assertThat(terms.number()).isEqualTo("Article2");
        assertThat(terms.title()).isEqualTo("Late refund");
        assertThat(terms.quote()).isEqualTo(new QuestionDraftOutput.Quote(lateGuide, 50, 50));
        assertThat(accepted.productGuideEvidence()).containsExactly(terms.quote());
    }

    private String idForLatePage(String catalog, String prefix) {
        var match = Pattern.compile("(?m)^(" + prefix + "\\d+) \\[PDF page 50] Late refund for written claims:")
                .matcher(catalog);
        assertThat(match.find()).isTrue();
        return match.group(1);
    }
}
