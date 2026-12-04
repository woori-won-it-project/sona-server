package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.AnalysisJson.invalid;
import static com.sona.api.document.application.analysis.AnalysisJson.requireFields;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QuestionDraftOutput {
    private static final Logger log = LoggerFactory.getLogger(QuestionDraftOutput.class);
    private final AnalysisJson json;

    QuestionDraftOutput(ObjectMapper mapper) {
        json = new AnalysisJson(mapper);
    }

    ObjectNode schema() {
        var excerpt = json.fields();
        excerpt.set("excerptId", json.type("string"));
        var terms = excerpt.deepCopy();
        terms.set("kind", enumSchema(Kind.values()));

        var question = json.fields();
        question.set("text", json.type("string"));
        question.set("generationReason", json.type("string"));
        var option = json.fields();
        option.set("value", json.type("string"));
        option.set("correct", json.type("boolean"));
        option.set("critical", json.type("boolean"));
        question.set("options", json.array(json.object(option)));
        question.set("caseEvidence", json.array(json.object(excerpt)));
        question.set("termsEvidence", json.array(json.object(terms)));
        question.set("productGuideEvidence", json.array(json.object(excerpt)));

        var root = json.fields();
        var draftSchema = json.object(question);
        root.set("caseBasedQuestions", json.array(draftSchema));
        root.set("misunderstandingQuestions", json.array(draftSchema));
        return json.object(root);
    }

    List<Draft> parse(
            String payload,
            QuestionLimits limits,
            DraftCitationSources sources,
            DisputeCitationSources caseSources,
            Runnable checkDeadline) {
        checkDeadline.run();
        JsonNode caseRows;
        JsonNode misunderstandingRows;
        try {
            var root = json.read(payload);
            requireFields(root, "caseBasedQuestions", "misunderstandingQuestions");
            caseRows = root.path("caseBasedQuestions");
            misunderstandingRows = root.path("misunderstandingQuestions");
            if (!caseRows.isArray() || !misunderstandingRows.isArray()) {
                throw invalid();
            }
        } catch (BusinessException failure) {
            throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", "INVALID_MODEL_RESPONSE"));
        }

        var accepted = new ArrayList<Draft>();
        var keys = new HashSet<String>();
        var rejected = new LinkedHashMap<String, Integer>();
        var candidateTypes = Map.of("CASE_BASED", caseRows.size(), "MISUNDERSTANDING", misunderstandingRows.size());
        var rejectedByType = new LinkedHashMap<String, Map<String, Integer>>();
        var rows = new ArrayList<JsonNode>();
        caseRows.forEach(rows::add);
        misunderstandingRows.forEach(rows::add);
        int caseCount = 0;
        int misunderstandingCount = 0;
        boolean malformed = false;
        for (int index = 0; index < rows.size(); index++) {
            boolean caseBased = index < caseRows.size();
            var source = caseBased ? SourceType.CASE_BASED : SourceType.MISUNDERSTANDING;
            var row = rows.get(index);
            if (accepted.size() == limits.total()) {
                continue;
            }
            checkDeadline.run();
            if (!hasQuestionShape(row)) {
                malformed = true;
                rejected.merge("INVALID_QUESTION_FORMAT", 1, Integer::sum);
                rejectedByType
                        .computeIfAbsent(source.name(), ignored -> new LinkedHashMap<>())
                        .merge("INVALID_QUESTION_FORMAT", 1, Integer::sum);
                continue;
            }
            try {
                var draft = parseQuestion(row, source, sources, caseSources);
                if (caseBased ? caseCount >= limits.caseBased() : misunderstandingCount >= limits.misunderstanding()) {
                    continue;
                }
                String key = questionKey(draft.text());
                if (keys.contains(key)) {
                    continue;
                }
                accepted.add(draft);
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
                        .computeIfAbsent(source.name(), ignored -> new LinkedHashMap<>())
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
        if (malformed && accepted.isEmpty()) {
            throw new BusinessException(
                    ErrorCode.AI_CALL_FAILED,
                    Map.of("reason", "INVALID_MODEL_RESPONSE", "rejected", Map.copyOf(rejected)));
        }
        return List.copyOf(accepted);
    }

    private boolean hasQuestionShape(JsonNode row) {
        try {
            requireFields(
                    row,
                    "text",
                    "generationReason",
                    "options",
                    "caseEvidence",
                    "termsEvidence",
                    "productGuideEvidence");
            AnalysisJson.list(row.path("options"), option -> {
                requireFields(option, "value", "correct", "critical");
                if (!option.path("value").isTextual()
                        || !option.path("correct").isBoolean()
                        || !option.path("critical").isBoolean()) {
                    throw invalid();
                }
                return option;
            });
            AnalysisJson.list(row.path("termsEvidence"), evidence -> {
                requireFields(evidence, "excerptId", "kind");
                excerptId(evidence);
                return enumValue(evidence.path("kind"), Kind.class);
            });
            for (String field : List.of("caseEvidence", "productGuideEvidence")) {
                AnalysisJson.list(row.path(field), evidence -> {
                    requireFields(evidence, "excerptId");
                    return excerptId(evidence);
                });
            }
            return row.path("text").isTextual() && row.path("generationReason").isTextual();
        } catch (BusinessException failure) {
            return false;
        }
    }

    private Draft parseQuestion(
            JsonNode row, SourceType sourceType, DraftCitationSources sources, DisputeCitationSources caseSources) {
        parseField("INVALID_QUESTION_FIELDS", () -> {
            requireFields(
                    row,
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
                        () -> AnalysisJson.list(row.path("termsEvidence"), value -> {
                            requireFields(value, "excerptId", "kind");
                            String id = excerptId(value);
                            var kind = enumValue(value.path("kind"), Kind.class);
                            return parseField("TERMS_QUOTE_MISMATCH", () -> sources.termsEvidence(id, kind));
                        }))
                .stream()
                .distinct()
                .toList();
        var cases = parseField(
                "INVALID_DISPUTE_EVIDENCE",
                () -> AnalysisJson.list(row.path("caseEvidence"), value -> {
                    requireFields(value, "excerptId");
                    return caseSources.resolve(excerptId(value));
                }));
        cases = cases.stream().distinct().toList();
        var guide = parseField(
                        "INVALID_PRODUCT_GUIDE_EVIDENCE",
                        () -> AnalysisJson.list(row.path("productGuideEvidence"), value -> {
                            requireFields(value, "excerptId");
                            String id = excerptId(value);
                            return parseField("PRODUCT_GUIDE_QUOTE_MISMATCH", () -> sources.guideQuote(id));
                        }))
                .stream()
                .distinct()
                .toList();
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

    private String excerptId(JsonNode value) {
        return AnalysisJson.string(value.path("excerptId"), 32);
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
