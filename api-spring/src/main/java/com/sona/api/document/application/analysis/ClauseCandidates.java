package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;

final class ClauseCandidates {
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    ClauseCandidates(ObjectMapper mapper) {
        this.mapper = mapper;
        this.reader = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    ObjectNode schema() {
        var root = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        root.putArray("required").add("clauses");
        var items = root.putObject("properties")
                .putObject("clauses")
                .put("type", "array")
                .putObject("items")
                .put("type", "object")
                .put("additionalProperties", false);
        items.putArray("required")
                .add("number")
                .add("title")
                .add("text")
                .add("startPage")
                .add("endPage");
        var fields = items.putObject("properties");
        fields.putObject("number").put("type", "string");
        fields.putObject("title").putArray("type").add("string").add("null");
        fields.putObject("text").put("type", "string");
        fields.putObject("startPage").put("type", "integer");
        fields.putObject("endPage").put("type", "integer");
        return root;
    }

    List<Candidate> parse(String json, int pagesInWindow) {
        try {
            var root = reader.readTree(json);
            var clauses = root.path("clauses");
            if (!root.isObject() || root.size() != 1 || !clauses.isArray()) {
                throw invalid();
            }
            var candidates = new ArrayList<Candidate>();
            for (JsonNode clause : clauses) {
                candidates.add(parseClause(clause, pagesInWindow));
            }
            return List.copyOf(candidates);
        } catch (JsonProcessingException failure) {
            throw invalid();
        }
    }

    private Candidate parseClause(JsonNode clause, int pagesInWindow) {
        if (!clause.isObject() || clause.size() != 5) {
            throw invalid();
        }
        var number = readString(clause.path("number"), 50);
        var title = clause.path("title").isNull() ? null : readString(clause.path("title"), 255);
        var text = readString(clause.path("text"), Integer.MAX_VALUE);
        int start = readPage(clause.path("startPage"), pagesInWindow);
        int end = readPage(clause.path("endPage"), pagesInWindow);
        if (start > end) {
            throw invalid();
        }
        return new Candidate(number, title, text, start, end);
    }

    private String readString(JsonNode node, int maxLength) {
        if (!node.isTextual() || node.textValue().isBlank() || node.textValue().length() > maxLength) {
            throw invalid();
        }
        return node.textValue();
    }

    private int readPage(JsonNode node, int pagesInWindow) {
        if (!node.isIntegralNumber()
                || !node.canConvertToInt()
                || node.intValue() < 1
                || node.intValue() > pagesInWindow) {
            throw invalid();
        }
        return node.intValue();
    }

    private BusinessException invalid() {
        return new BusinessException(ErrorCode.AI_CALL_FAILED);
    }

    record Candidate(String number, String title, String text, int startPage, int endPage) {}
}
