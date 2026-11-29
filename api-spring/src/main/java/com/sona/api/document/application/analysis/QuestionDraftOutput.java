package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.AnalysisJson.invalid;
import static com.sona.api.document.application.analysis.AnalysisJson.requireFields;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

final class QuestionDraftOutput {
    private final AnalysisJson json;

    QuestionDraftOutput(ObjectMapper mapper) {
        json = new AnalysisJson(mapper);
    }

    ObjectNode schema() {
        var quote = json.fields();
        quote.set("text", json.type("string"));
        quote.set("startPage", json.type("integer"));
        quote.set("endPage", json.type("integer"));
        quote.set("printedPageLabel", json.nullableString());
        var quoteSchema = json.object(quote);

        var terms = json.fields();
        terms.set("number", json.type("string"));
        terms.set("title", json.nullableString());
        terms.set("paragraph", json.nullableString());
        terms.set("subparagraph", json.nullableString());
        terms.set("kind", enumSchema(Kind.values()));
        terms.set("quote", quoteSchema);

        var question = json.fields();
        question.set("sourceType", enumSchema(SourceType.values()));
        question.set("text", json.type("string"));
        question.set("generationReason", json.type("string"));
        question.set("termsEvidence", json.array(json.object(terms)));
        question.set("productGuideEvidence", json.array(quoteSchema));

        var root = json.fields();
        root.set("questions", json.array(json.object(question)));
        return json.object(root);
    }

    List<Draft> parse(String payload, QuestionLimits limits, int termsPageCount, int guidePageCount) {
        var root = json.read(payload);
        requireFields(root, "questions");
        var questions = root.path("questions");
        if (!questions.isArray() || questions.size() > limits.total()) {
            throw invalid();
        }
        var keys = new HashSet<String>();
        var drafts = AnalysisJson.list(questions, row -> parseQuestion(row, termsPageCount, guidePageCount, keys));
        long caseCount = drafts.stream()
                .filter(draft -> draft.sourceType() == SourceType.CASE_BASED)
                .count();
        if (caseCount > limits.caseBased() || drafts.size() - caseCount > limits.misunderstanding()) {
            throw invalid();
        }
        return drafts;
    }

    private Draft parseQuestion(JsonNode row, int termsPages, int guidePages, HashSet<String> keys) {
        requireFields(row, "sourceType", "text", "generationReason", "termsEvidence", "productGuideEvidence");
        String text = AnalysisJson.string(row.path("text"), Integer.MAX_VALUE);
        String key = Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("(?U)\\s+", " ")
                .strip();
        if (!key.codePoints().anyMatch(Character::isLetterOrDigit)
                || !key.endsWith("?")
                || key.indexOf('?') != key.length() - 1
                || text.lines().count() != 1
                || !keys.add(key)) {
            throw invalid();
        }
        var terms = AnalysisJson.list(row.path("termsEvidence"), value -> parseTerms(value, termsPages));
        var guide = AnalysisJson.list(row.path("productGuideEvidence"), value -> parseQuote(value, guidePages));
        if (guide.isEmpty() || terms.stream().noneMatch(evidence -> evidence.kind() == Kind.MAIN)) {
            throw invalid();
        }
        return new Draft(
                enumValue(row.path("sourceType"), SourceType.class),
                text,
                AnalysisJson.string(row.path("generationReason"), Integer.MAX_VALUE),
                terms,
                guide);
    }

    private TermsEvidence parseTerms(JsonNode node, int pageCount) {
        requireFields(node, "number", "title", "paragraph", "subparagraph", "kind", "quote");
        return new TermsEvidence(
                AnalysisJson.string(node.path("number"), 50),
                AnalysisJson.nullableString(node.path("title"), 255),
                AnalysisJson.nullableString(node.path("paragraph"), Integer.MAX_VALUE),
                AnalysisJson.nullableString(node.path("subparagraph"), Integer.MAX_VALUE),
                enumValue(node.path("kind"), Kind.class),
                parseQuote(node.path("quote"), pageCount));
    }

    private Quote parseQuote(JsonNode node, int pageCount) {
        requireFields(node, "text", "startPage", "endPage", "printedPageLabel");
        int start = AnalysisJson.page(node.path("startPage"), pageCount);
        int end = AnalysisJson.page(node.path("endPage"), pageCount);
        if (end < start) {
            throw invalid();
        }
        return new Quote(
                AnalysisJson.string(node.path("text"), Integer.MAX_VALUE),
                start,
                end,
                AnalysisJson.nullableString(node.path("printedPageLabel"), Integer.MAX_VALUE));
    }

    private ObjectNode enumSchema(Enum<?>[] values) {
        var field = json.type("string");
        var names = field.putArray("enum");
        for (Enum<?> value : values) {
            names.add(value.name());
        }
        return field;
    }

    private <E extends Enum<E>> E enumValue(JsonNode value, Class<E> type) {
        try {
            return Enum.valueOf(type, AnalysisJson.string(value, Integer.MAX_VALUE));
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    enum SourceType {
        CASE_BASED,
        MISUNDERSTANDING
    }

    enum Kind {
        MAIN,
        EXCEPTION,
        REFERENCE,
        APPENDIX
    }

    record Quote(String text, int startPage, int endPage, String printedPageLabel) {}

    record TermsEvidence(String number, String title, String paragraph, String subparagraph, Kind kind, Quote quote) {}

    record Draft(
            SourceType sourceType,
            String text,
            String generationReason,
            List<TermsEvidence> termsEvidence,
            List<Quote> productGuideEvidence) {}
}
