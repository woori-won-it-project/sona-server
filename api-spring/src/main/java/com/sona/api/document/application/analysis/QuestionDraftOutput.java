package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.AnalysisJson.invalid;
import static com.sona.api.document.application.analysis.AnalysisJson.requireFields;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QuestionDraftOutput {
    private static final Logger log = LoggerFactory.getLogger(QuestionDraftOutput.class);
    private final AnalysisJson json;

    QuestionDraftOutput(ObjectMapper mapper) {
        json = new AnalysisJson(mapper);
    }

    ObjectNode schema() {
        var quote = json.fields();
        quote.set("text", json.type("string"));
        quote.set("startPage", json.type("integer"));
        quote.set("endPage", json.type("integer"));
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
        var option = json.fields();
        option.set("value", json.type("string"));
        option.set("correct", json.type("boolean"));
        option.set("critical", json.type("boolean"));
        question.set("options", json.array(json.object(option)));
        var caseEvidence = json.fields();
        caseEvidence.set("caseKey", json.type("string"));
        caseEvidence.set("quote", json.type("string"));
        question.set("caseEvidence", json.array(json.object(caseEvidence)));
        question.set("termsEvidence", json.array(json.object(terms)));
        question.set("productGuideEvidence", json.array(quoteSchema));

        var root = json.fields();
        root.set("questions", json.array(json.object(question)));
        return json.object(root);
    }

    List<Draft> parse(
            String payload,
            QuestionLimits limits,
            int termsPageCount,
            int guidePageCount,
            Runnable checkDeadline,
            UnaryOperator<Draft> verify) {
        JsonNode rows;
        try {
            var root = json.read(payload);
            requireFields(root, "questions");
            rows = root.path("questions");
            if (!rows.isArray()) {
                throw invalid();
            }
        } catch (BusinessException failure) {
            throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", "INVALID_MODEL_RESPONSE"));
        }

        var accepted = new ArrayList<Draft>();
        var keys = new HashSet<String>();
        var rejected = new LinkedHashMap<String, Integer>();
        var candidateTypes = new LinkedHashMap<String, Integer>();
        var rejectedByType = new LinkedHashMap<String, Map<String, Integer>>();
        int caseCount = 0;
        int misunderstandingCount = 0;
        for (var row : rows) {
            String source = switch (row.path("sourceType").asText()) {
                case "CASE_BASED" -> "CASE_BASED";
                case "MISUNDERSTANDING" -> "MISUNDERSTANDING";
                default -> "UNKNOWN";
            };
            candidateTypes.merge(source, 1, Integer::sum);
            if (accepted.size() == limits.total()) {
                continue;
            }
            checkDeadline.run();
            try {
                var draft = parseQuestion(row, termsPageCount, guidePageCount);
                boolean caseBased = draft.sourceType() == SourceType.CASE_BASED;
                if (caseBased ? caseCount >= limits.caseBased() : misunderstandingCount >= limits.misunderstanding()) {
                    continue;
                }
                String key = questionKey(draft.text());
                if (keys.contains(key)) {
                    continue;
                }
                accepted.add(verify.apply(draft));
                keys.add(key);
                if (caseBased) {
                    caseCount++;
                } else {
                    misunderstandingCount++;
                }
            } catch (BusinessException failure) {
                if (failure.getErrorCode() != ErrorCode.AI_CALL_FAILED) {
                    throw failure;
                }
                var details = failure.getDetails();
                String reason = details != null && details.get("reason") instanceof String value
                        ? value
                        : "INVALID_QUESTION_FORMAT";
                rejected.merge(reason, 1, Integer::sum);
                rejectedByType
                        .computeIfAbsent(source, ignored -> new LinkedHashMap<>())
                        .merge(reason, 1, Integer::sum);
            }
        }
        checkDeadline.run();
        log.info(
                "Question draft outcome: candidates={}, verified={{CASE_BASED={}, MISUNDERSTANDING={}}}, rejected={}",
                candidateTypes,
                caseCount,
                misunderstandingCount,
                rejectedByType);
        if (!rows.isEmpty() && accepted.isEmpty()) {
            throw new BusinessException(
                    ErrorCode.AI_CALL_FAILED,
                    Map.of("reason", "NO_VERIFIED_QUESTIONS", "rejected", Map.copyOf(rejected)));
        }
        return List.copyOf(accepted);
    }

    private Draft parseQuestion(JsonNode row, int termsPages, int guidePages) {
        parseField("INVALID_QUESTION_FIELDS", () -> {
            requireFields(
                    row,
                    "sourceType",
                    "text",
                    "generationReason",
                    "options",
                    "caseEvidence",
                    "termsEvidence",
                    "productGuideEvidence");
            return row;
        });
        String text = parseField("INVALID_QUESTION_TEXT", () -> parseQuestionText(row.path("text")));
        var options = parseField("INVALID_OPTIONS", () -> parseOptions(row.path("options")));
        var terms = parseField(
                "INVALID_TERMS_EVIDENCE",
                () -> AnalysisJson.list(row.path("termsEvidence"), value -> parseTerms(value, termsPages)));
        var cases = parseField(
                "INVALID_DISPUTE_EVIDENCE", () -> AnalysisJson.list(row.path("caseEvidence"), this::parseCaseEvidence));
        var guide = parseField(
                "INVALID_PRODUCT_GUIDE_EVIDENCE",
                () -> AnalysisJson.list(row.path("productGuideEvidence"), value -> parseQuote(value, guidePages)));
        var sourceType = parseField("INVALID_SOURCE_TYPE", () -> enumValue(row.path("sourceType"), SourceType.class));
        var generationReason = parseField(
                "INVALID_GENERATION_REASON",
                () -> AnalysisJson.string(row.path("generationReason"), Integer.MAX_VALUE));
        if (guide.isEmpty()) {
            throw invalidField("MISSING_PRODUCT_GUIDE_EVIDENCE");
        }
        if (terms.stream().noneMatch(evidence -> evidence.kind() == Kind.MAIN)) {
            throw invalidField("MISSING_MAIN_TERMS_EVIDENCE");
        }
        boolean hasCaseEvidence = !cases.isEmpty();
        if ((sourceType == SourceType.CASE_BASED) != hasCaseEvidence) {
            throw invalidField("INCONSISTENT_DISPUTE_EVIDENCE");
        }
        return new Draft(sourceType, text, generationReason, options, cases, terms, guide);
    }

    private String parseQuestionText(JsonNode value) {
        String text = AnalysisJson.string(value, Integer.MAX_VALUE).strip();
        String key = questionKey(text);
        if (!key.codePoints().anyMatch(Character::isLetterOrDigit)
                || text.lines().count() != 1) {
            throw invalid();
        }
        int questionMark = key.indexOf('?');
        if (questionMark >= 0 && questionMark == key.length() - 1) {
            return text;
        }
        if (questionMark < 0 && key.matches(".*(?:나요|까요|인가요|입니까|습니까)$")) {
            return text + "?";
        }
        throw invalid();
    }

    private List<Option> parseOptions(JsonNode field) {
        var options = AnalysisJson.list(field, this::parseOption);
        if (options.size() != 3
                || options.stream().filter(Option::correct).count() != 1
                || options.stream().map(Option::value).distinct().count() != 3) {
            throw invalid();
        }
        return options;
    }

    private <T> T parseField(String reason, Supplier<T> parse) {
        try {
            return parse.get();
        } catch (BusinessException failure) {
            if (failure.getErrorCode() != ErrorCode.AI_CALL_FAILED || failure.getDetails() != null) {
                throw failure;
            }
            throw invalidField(reason);
        }
    }

    private BusinessException invalidField(String reason) {
        return new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", reason));
    }

    private String questionKey(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("(?U)\\s+", " ")
                .strip();
    }

    private CaseEvidence parseCaseEvidence(JsonNode node) {
        requireFields(node, "caseKey", "quote");
        return new CaseEvidence(
                AnalysisJson.string(node.path("caseKey"), 80), AnalysisJson.string(node.path("quote"), 2000), null);
    }

    List<Draft> verifyCaseEvidence(List<Draft> drafts, List<DisputeHit> hits) {
        return drafts.stream()
                .map(draft -> {
                    var verified = draft.caseEvidence().stream()
                            .map(evidence -> {
                                var hit = hits.stream()
                                        .filter(candidate -> candidate.caseKey().equals(evidence.caseKey()))
                                        .filter(candidate -> compact(candidate.bestChunkText())
                                                .contains(compact(evidence.quote())))
                                        .findFirst()
                                        .orElseThrow(AnalysisJson::invalid);
                                return new CaseEvidence(evidence.caseKey(), evidence.quote(), hit.bestChunkId());
                            })
                            .toList();
                    if (draft.sourceType() == SourceType.CASE_BASED && verified.isEmpty()) {
                        throw AnalysisJson.invalid();
                    }
                    return new Draft(
                            draft.sourceType(),
                            draft.text(),
                            draft.generationReason(),
                            draft.options(),
                            verified,
                            draft.termsEvidence(),
                            draft.productGuideEvidence());
                })
                .toList();
    }

    private String compact(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).replaceAll("(?U)\\s+", "");
    }

    private Option parseOption(JsonNode node) {
        requireFields(node, "value", "correct", "critical");
        String value = Normalizer.normalize(AnalysisJson.string(node.path("value"), 32), Normalizer.Form.NFKC)
                .strip();
        if (!value.matches("(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\\.[0-9]+)?")
                || !node.path("correct").isBoolean()
                || !node.path("critical").isBoolean()
                || (node.path("correct").asBoolean() && node.path("critical").asBoolean())) {
            throw invalid();
        }
        String numeric =
                new BigDecimal(value.replace(",", "")).stripTrailingZeros().toPlainString();
        if (numeric.length() > 12) {
            throw invalid();
        }
        return new Option(
                numeric, node.path("correct").asBoolean(), node.path("critical").asBoolean());
    }

    private String optionalEvidenceLabel(JsonNode value, int maxLength) {
        if (value.isNull() || (value.isTextual() && value.textValue().isBlank())) {
            return null;
        }
        return AnalysisJson.string(value, maxLength).strip();
    }

    private TermsEvidence parseTerms(JsonNode node, int pageCount) {
        requireFields(node, "number", "title", "paragraph", "subparagraph", "kind", "quote");
        return new TermsEvidence(
                AnalysisJson.string(node.path("number"), 50),
                optionalEvidenceLabel(node.path("title"), 255),
                optionalEvidenceLabel(node.path("paragraph"), Integer.MAX_VALUE),
                optionalEvidenceLabel(node.path("subparagraph"), Integer.MAX_VALUE),
                enumValue(node.path("kind"), Kind.class),
                parseQuote(node.path("quote"), pageCount));
    }

    private Quote parseQuote(JsonNode node, int pageCount) {
        requireFields(node, "text", "startPage", "endPage");
        int start;
        int end;
        try {
            start = AnalysisJson.page(node.path("startPage"), pageCount);
            end = AnalysisJson.page(node.path("endPage"), pageCount);
            if (end < start) {
                throw invalid();
            }
        } catch (BusinessException failure) {
            throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", "INVALID_PDF_PAGE"));
        }
        return new Quote(AnalysisJson.string(node.path("text"), Integer.MAX_VALUE), start, end);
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

    record Quote(String text, int startPage, int endPage) {}

    record TermsEvidence(String number, String title, String paragraph, String subparagraph, Kind kind, Quote quote) {}

    record Option(String value, boolean correct, boolean critical) {}

    record CaseEvidence(String caseKey, String quote, Long chunkId) {}

    record Draft(
            SourceType sourceType,
            String text,
            String generationReason,
            List<Option> options,
            List<CaseEvidence> caseEvidence,
            List<TermsEvidence> termsEvidence,
            List<Quote> productGuideEvidence) {}
}
