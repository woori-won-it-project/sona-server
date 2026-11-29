package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.analysis.ClauseCandidates.Candidate;
import com.sona.api.document.application.analysis.ReviewPdfExtractor.GuidePassage;
import com.sona.api.document.application.analysis.ReviewPdfExtractor.PageWindows;
import com.sona.api.document.application.analysis.ReviewPdfExtractor.VerifiedClause;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesClient.Request;
import com.sona.api.global.openai.ResponsesClient.Text;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class ReviewPdfExtractorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final DocumentStorage storage = mock(DocumentStorage.class);

    @Test
    void mapsCrossPageClausesAndDeduplicatesOverlappingWindowsInSourceOrder() throws Exception {
        String first = "Article 1 (Purpose)\nText one.";
        String second = "Article 2 (Payment)\nText two.";
        String continuation = "Payment continues.";
        String third = "Article 3 (Term)\nText three.";
        stubDocuments("Cover", first, second, continuation, third, "", "Chapter 2 End");
        var requests = new ArrayList<Request>();
        var extractor = extractor(2, request -> {
            requests.add(request);
            String text = pdfText(request);
            if (isGuide(request)) {
                assertThat(((Pdf) request.content().get(1)).filename()).isEqualTo("product-guide.pdf");
                assertThat(text).doesNotContain("Article");
                if (text.contains("Guide")) {
                    assertThat(text).doesNotContain("Disclosure");
                    return passages(new GuideCandidates.Candidate("Only upon claim.", 2, 2));
                }
                assertThat(text).contains("Disclosure");
                return passages(
                        new GuideCandidates.Candidate("Only upon claim.", 1, 1),
                        new GuideCandidates.Candidate("Disclosure", 2, 2));
            }
            if (text.contains("Cover")) {
                return clauses(
                        candidate(2, "Payment", second + "\n" + continuation, 3, 4),
                        candidate(1, "Purpose", first, 2, 2));
            }
            if (text.contains("Payment continues.")) {
                return clauses(
                        candidate(3, "Term", third, 3, 3), candidate(2, "Payment", second + "\n" + continuation, 1, 2));
            }
            return clauses(candidate(3, "Term", third, 1, 1));
        });

        var result = extractor.extract("terms", "guide");
        assertThat(result.clauses())
                .containsExactly(
                        new VerifiedClause("Article 1", "Purpose", first, 2, 2, 1),
                        new VerifiedClause("Article 2", "Payment", second + "\n" + continuation, 3, 4, 2),
                        new VerifiedClause("Article 3", "Term", third, 5, 5, 3));
        assertThat(result.productGuidePassages())
                .containsExactly(new GuidePassage("Only upon claim.", 2, 2), new GuidePassage("Disclosure", 3, 3));
        assertThat(requests).hasSize(5).allMatch(request -> request.timeout().compareTo(Duration.ofSeconds(1)) <= 0);
    }

    @Test
    void extendsAWindowWhenTheOverlapDoesNotContainTheHeading() throws Exception {
        String first = "Article 1 (Purpose)\nBeginning.";
        String partial = first + "\nMiddle.";
        String full = partial + "\nEnd.";
        stubDocuments("Cover", "", first, "Middle.", "End.", "", "Chapter 2 Back cover");
        var starts = new ArrayList<String>();
        var extractor = extractor(1, request -> {
            if (isGuide(request)) {
                return passages();
            }
            var text = (Text) request.content().getFirst();
            starts.add(text.text());
            String source = pdfText(request);
            if (source.contains("Cover")) {
                return clauses(candidate(1, "Purpose", partial, 3, 4));
            }
            if (text.text().contains("beginning on local page 1")) {
                assertThat(source).startsWith("Article 1").contains("End.").doesNotContain("Back cover");
                return clauses(candidate(1, "Purpose", full, 1, 3));
            }
            return clauses();
        });
        assertThat(extractor.extract("terms", "guide").clauses())
                .containsExactly(new VerifiedClause("Article 1", "Purpose", full, 3, 5, 1));
        assertThat(starts).hasSize(3);
    }

    @Test
    void rejectsUnresolvedBoundaryInsteadOfReturningAnEarlierValidClause() throws Exception {
        String first = "Article 1\nGood.";
        String second = "Article 2\nBeginning.";
        stubDocuments("Cover", first, second, "Middle.", "Ending.", "", "Chapter 2 Back cover");
        var extractor = extractor(
                1,
                request -> pdfText(request).contains("Cover")
                        ? clauses(candidate(1, null, first, 2, 2), candidate(2, null, second + "\nMiddle.", 3, 4))
                        : clauses());
        assertThatThrownBy(() -> extractor.extract("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
    }

    @Test
    void doesNotRepeatAWindowThatCannotCoverTheVerifiedArticleEnd() throws Exception {
        String partial = "Article 1\nBeginning.";
        stubDocuments(partial, "", "", "", "Ending.", "", "Chapter 2 Back cover");
        var requests = new ArrayList<Request>();
        var extractor = extractor(1, request -> {
            requests.add(request);
            return pdfText(request).contains("Beginning.") ? clauses(candidate(1, null, partial, 1, 1)) : clauses();
        });
        assertThatThrownBy(() -> extractor.extract("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
        assertThat(requests).hasSize(2).allMatch(request -> !isGuide(request));
    }

    @Test
    void rejectsAnOmittedClauseEvenWhenOtherCandidatesAreValid() throws Exception {
        String first = "Article 1 (Purpose)\nText one.";
        stubDocuments(first + "\nArticle 2 (Payment)\nText two.");
        var extractor =
                extractor(1, request -> isGuide(request) ? passages() : clauses(candidate(1, "Purpose", first, 1, 1)));
        assertThatThrownBy(() -> extractor.extract("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
    }

    @Test
    void rejectsAnEmptyWindowWhenItContainsAnUnreturnedArticle() throws Exception {
        String first = "Article 1\nText one.";
        stubDocuments(first, "", "", "", "Article 2\nText two.");
        var extractor = extractor(1, request -> {
            if (isGuide(request)) {
                return passages();
            }
            return pdfText(request).contains("Text one.") ? clauses(candidate(1, null, first, 1, 1)) : clauses();
        });
        assertThatThrownBy(() -> extractor.extract("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
    }

    @Test
    void ignoresExplicitContentsEntriesAndKeepsRepeatedNumbersAtDifferentLocations() throws Exception {
        String first = "Article 1 (Purpose)\nText one.";
        String rider = "Article 1 (Purpose)\nRider text.";
        stubDocuments(
                "Contents\nArticle 1 (Purpose) .... 2\nArticle 1 (Purpose) .... 4", first, "Chapter 2 Riders", rider);
        var extractor = extractor(1, request -> {
            if (isGuide(request)) {
                return passages();
            }
            var entry = candidate(1, "Purpose", first, 2, 2);
            return clauses(entry, entry, candidate(1, "Purpose", rider, 4, 4));
        });
        assertThat(extractor.extract("terms", "guide").clauses())
                .containsExactly(
                        new VerifiedClause("Article 1", "Purpose", first, 2, 2, 1),
                        new VerifiedClause("Article 1", "Purpose", rider, 4, 4, 2));
    }

    @Test
    void rejectsGuidePassagesThatOmitPartOfTheSourceLine() throws Exception {
        String article = "Article 1\nTerms text.";
        stubDocuments(article);
        var extractor = extractor(
                1,
                request -> isGuide(request)
                        ? passages(new GuideCandidates.Candidate("upon claim.", 2, 2))
                        : clauses(candidate(1, null, article, 1, 1)));
        assertThatThrownBy(() -> extractor.extract("terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
    }

    private ReviewPdfExtractor extractor(int overlap, ResponsesClient fake) {
        var settings = new ReviewPdfExtractor.Settings(
                "test-model",
                new PageWindows(4, overlap),
                new PageWindows(2, 1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(8));
        return new ReviewPdfExtractor(storage, fake, mapper, settings);
    }

    private void stubDocuments(String... pages) throws IOException {
        byte[] terms = PdfFixture.pdf(pages);
        byte[] guide = PdfFixture.pdf("Guide", "Only upon claim.", "Disclosure");
        when(storage.get("terms")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(terms)));
        when(storage.get("guide")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(guide)));
    }

    private Completed clauses(Candidate... candidates) {
        return new Completed(mapper.valueToTree(Map.of("clauses", candidates)).toString());
    }

    private Completed passages(GuideCandidates.Candidate... candidates) {
        return new Completed(mapper.valueToTree(Map.of("passages", candidates)).toString());
    }

    private boolean isGuide(Request request) {
        return "product_guide_passages".equals(request.schemaName());
    }

    private Candidate candidate(int number, String title, String text, int start, int end) {
        return new Candidate("Article " + number, title, text, start, end);
    }

    private String pdfText(Request request) {
        var input = (Pdf) request.content().get(1);
        try (var pdf = Loader.loadPDF(input.bytes())) {
            return new PDFTextStripper().getText(pdf);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
