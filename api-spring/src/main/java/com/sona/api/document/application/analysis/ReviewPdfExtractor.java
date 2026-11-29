package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.analysis.AnalysisPdf.Window;
import com.sona.api.document.application.analysis.PdfClauseVerifier.Span;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import com.sona.api.global.openai.ResponsesClient.Completed;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import com.sona.api.global.openai.ResponsesClient.Request;
import com.sona.api.global.openai.ResponsesClient.Text;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import org.springframework.core.io.ClassPathResource;

public final class ReviewPdfExtractor {
    private final DocumentStorage storage;
    private final ResponsesClient client;
    private final ClauseCandidates termsCandidates;
    private final GuideCandidates guideCandidates;
    private final Settings settings;
    private final ExtractionPrompt termsPrompt;
    private final ExtractionPrompt guidePrompt;
    private final LongSupplier nanoTime;

    public ReviewPdfExtractor(DocumentStorage storage, ResponsesClient client, ObjectMapper mapper, Settings settings) {
        this(storage, client, mapper, settings, System::nanoTime);
    }

    ReviewPdfExtractor(
            DocumentStorage storage,
            ResponsesClient client,
            ObjectMapper mapper,
            Settings settings,
            LongSupplier nanoTime) {
        this.storage = storage;
        this.client = client;
        this.termsCandidates = new ClauseCandidates(mapper);
        this.guideCandidates = new GuideCandidates(mapper);
        this.settings = settings;
        this.nanoTime = nanoTime;
        this.termsPrompt = new ExtractionPrompt(
                "terms.pdf", "terms_clauses", loadPrompt("terms_clause_extraction_v1.md"), termsCandidates.schema());
        this.guidePrompt = new ExtractionPrompt(
                "product-guide.pdf",
                "product_guide_passages",
                loadPrompt("product_guide_passages_v1.md"),
                guideCandidates.schema());
    }

    public Result extract(String termsKey, String productGuideKey) {
        long started = nanoTime.getAsLong();
        Runnable checkDeadline = () -> requireTimeRemaining(started);
        try (var guide = AnalysisPdf.open(storage, productGuideKey, checkDeadline);
                var terms = AnalysisPdf.open(storage, termsKey, checkDeadline)) {
            var guidePages = guide.readPages(checkDeadline);
            var termsPages = terms.readPages(checkDeadline);
            var clauses = extractTerms(terms, termsPages, started);
            var passages = extractGuide(guide, guidePages, started);
            requireTimeRemaining(started);
            return new Result(clauses, passages);
        } catch (IOException failure) {
            var exception = new BusinessException(ErrorCode.INTERNAL_ERROR);
            exception.initCause(failure);
            throw exception;
        }
    }

    private List<VerifiedClause> extractTerms(AnalysisPdf terms, List<String> pages, long started) throws IOException {
        var verifier = new PdfClauseVerifier(pages);
        var verified = new TreeMap<Integer, Span>();
        var boundary = new TreeMap<Integer, Span>();
        var windows = Window.partition(
                pages.size(), settings.terms().size(), settings.terms().overlap());
        for (Window window : windows) {
            collect(terms, verifier, window, verified, boundary, false, started);
        }

        Set<Window> followUps = new LinkedHashSet<>();
        for (Span span : boundary.values()) {
            if (!covers(verified.get(span.start()), span)) {
                int first = span.firstPage();
                int last = first + (Math.min(settings.terms().size(), pages.size() - first + 1) - 1);
                var followUp = new Window(first, last);
                if (!verifier.canCompleteIn(span, followUp)) {
                    throw invalid();
                }
                followUps.add(followUp);
            }
        }
        for (Window window : followUps) {
            collect(terms, verifier, window, verified, boundary, true, started);
        }
        if (verified.isEmpty()
                || boundary.values().stream().anyMatch(span -> !covers(verified.get(span.start()), span))) {
            throw invalid();
        }
        verifier.requireCoverage(verified.keySet());

        var result = new ArrayList<VerifiedClause>();
        int previousEnd = 0;
        for (Span clause : verified.values()) {
            if (clause.start() < previousEnd) {
                throw invalid();
            }
            result.add(new VerifiedClause(
                    clause.number(),
                    clause.title(),
                    clause.text(),
                    clause.firstPage(),
                    clause.lastPage(),
                    result.size() + 1));
            previousEnd = clause.end();
        }
        return List.copyOf(result);
    }

    private void collect(
            AnalysisPdf terms,
            PdfClauseVerifier verifier,
            Window window,
            Map<Integer, Span> verified,
            Map<Integer, Span> boundary,
            boolean followUp,
            long started)
            throws IOException {
        String scope = followUp ? " Return only clauses beginning on local page 1." : "";
        String json = request(terms, window, termsPrompt, scope, started);
        for (var candidate : termsCandidates.parse(json, window.size())) {
            if (followUp && candidate.startPage() != 1) {
                throw invalid();
            }
            var span = verifier.verify(candidate, window);
            if (!span.complete()) {
                boundary.merge(span.start(), span, (old, next) -> old.end() >= next.end() ? old : next);
            } else {
                var previous = verified.putIfAbsent(span.start(), span);
                if (previous != null && previous.end() != span.end()) {
                    throw invalid();
                }
            }
        }
    }

    private List<GuidePassage> extractGuide(AnalysisPdf guide, List<String> pages, long started) throws IOException {
        var index = new PdfTextIndex(pages);
        var byLocation = new TreeMap<PdfTextIndex.Match, GuidePassage>(
                Comparator.comparingInt(PdfTextIndex.Match::start).thenComparingInt(PdfTextIndex.Match::end));
        for (Window window : Window.partition(
                pages.size(), settings.guide().size(), settings.guide().overlap())) {
            String json = request(guide, window, guidePrompt, "", started);
            for (var candidate : guideCandidates.parse(json, window.size())) {
                int first = window.originalPage(candidate.startPage());
                int last = window.originalPage(candidate.endPage());
                var match = index.find(PdfTextIndex.compact(candidate.text()), first, last, index::coversWholeLines);
                byLocation.putIfAbsent(match, new GuidePassage(match.text(), first, last));
            }
        }
        return List.copyOf(byLocation.values());
    }

    private String request(AnalysisPdf document, Window window, ExtractionPrompt prompt, String scope, long started)
            throws IOException {
        requireTimeRemaining(started);
        var content = List.<ResponsesClient.Content>of(
                new Text("This PDF has " + window.size() + " local pages." + scope),
                new Pdf(prompt.filename(), document.copy(window, () -> requireTimeRemaining(started))));
        var outcome = client.respond(new Request(
                settings.model(),
                prompt.instructions(),
                content,
                prompt.schemaName(),
                prompt.schema(),
                requireTimeRemaining(started)));
        if (!(outcome instanceof Completed completed)) {
            throw invalid();
        }
        requireTimeRemaining(started);
        return completed.json();
    }

    private String loadPrompt(String filename) {
        try (var prompt = new ClassPathResource("prompts/" + filename).getInputStream()) {
            return new String(prompt.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("PDF extraction prompt could not be loaded", failure);
        }
    }

    private boolean covers(Span full, Span partial) {
        return full != null && full.end() >= partial.end();
    }

    private Duration requireTimeRemaining(long started) {
        long remaining = settings.totalTimeout().toNanos() - (nanoTime.getAsLong() - started);
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw invalid();
        }
        return Duration.ofNanos(Math.min(remaining, settings.requestTimeout().toNanos()));
    }

    private BusinessException invalid() {
        return new BusinessException(ErrorCode.AI_CALL_FAILED);
    }

    private record ExtractionPrompt(String filename, String schemaName, String instructions, ObjectNode schema) {}

    public record PageWindows(int size, int overlap) {
        public PageWindows {
            if (size < 1 || overlap < 0 || overlap >= size) {
                throw new IllegalArgumentException("Invalid PDF window size or overlap");
            }
        }
    }

    public record Settings(
            String model, PageWindows terms, PageWindows guide, Duration requestTimeout, Duration totalTimeout) {
        public Settings {
            if (model.isBlank()
                    || terms == null
                    || terms.size() < 2
                    || guide == null
                    || requestTimeout.toNanos() <= 0
                    || totalTimeout.toNanos() <= 0) {
                throw new IllegalArgumentException("Invalid PDF analysis settings");
            }
        }
    }

    public record VerifiedClause(String number, String title, String text, int startPage, int endPage, int sequence) {}

    public record GuidePassage(String text, int startPage, int endPage) {}

    public record Result(List<VerifiedClause> clauses, List<GuidePassage> productGuidePassages) {
        public Result {
            clauses = List.copyOf(clauses);
            productGuidePassages = List.copyOf(productGuidePassages);
        }
    }
}
