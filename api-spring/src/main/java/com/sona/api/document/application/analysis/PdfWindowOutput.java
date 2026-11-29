package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;

final class PdfWindowOutput {
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    PdfWindowOutput(ObjectMapper mapper) {
        this.mapper = mapper;
        this.reader = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    ObjectNode schema(String field, ObjectNode properties) {
        var root = object();
        root.putArray("required").add(field);
        var item = object();
        item.set("properties", properties);
        properties.fieldNames().forEachRemaining(item.putArray("required")::add);
        root.putObject("properties").putObject(field).put("type", "array").set("items", item);
        return root;
    }

    private ObjectNode object() {
        return mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
    }

    JsonNode rows(String json, String field) {
        try {
            var root = reader.readTree(json);
            var rows = root.path(field);
            if (!root.isObject() || root.size() != 1 || !rows.isArray()) {
                throw invalid();
            }
            return rows;
        } catch (JsonProcessingException failure) {
            throw invalid();
        }
    }

    static String string(JsonNode node, int maxLength) {
        if (!node.isTextual() || node.textValue().isBlank() || node.textValue().length() > maxLength) {
            throw invalid();
        }
        return node.textValue();
    }

    static Pages pages(JsonNode row, int pagesInWindow) {
        int start = page(row.path("startPage"), pagesInWindow);
        int end = page(row.path("endPage"), pagesInWindow);
        if (start > end) {
            throw invalid();
        }
        return new Pages(start, end);
    }

    private static int page(JsonNode node, int pagesInWindow) {
        if (!node.isIntegralNumber()
                || !node.canConvertToInt()
                || node.intValue() < 1
                || node.intValue() > pagesInWindow) {
            throw invalid();
        }
        return node.intValue();
    }

    static BusinessException invalid() {
        return new BusinessException(ErrorCode.AI_CALL_FAILED);
    }

    record Pages(int start, int end) {}
}
