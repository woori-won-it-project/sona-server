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
import java.util.function.Function;

final class AnalysisJson {
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    AnalysisJson(ObjectMapper mapper) {
        this.mapper = mapper;
        reader = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    ObjectNode fields() {
        return mapper.createObjectNode();
    }

    ObjectNode type(String type) {
        return fields().put("type", type);
    }

    ObjectNode nullableString() {
        var field = fields();
        field.putArray("type").add("string").add("null");
        return field;
    }

    ObjectNode array(JsonNode items) {
        var array = type("array");
        array.set("items", items);
        return array;
    }

    ObjectNode object(ObjectNode properties) {
        var schema = type("object").put("additionalProperties", false);
        schema.set("properties", properties);
        properties.fieldNames().forEachRemaining(schema.putArray("required")::add);
        return schema;
    }

    JsonNode read(String json) {
        if (json == null) {
            throw invalid();
        }
        try {
            return reader.readTree(json);
        } catch (JsonProcessingException failure) {
            throw invalid();
        }
    }

    static void requireFields(JsonNode value, String... fields) {
        if (!value.isObject() || value.size() != fields.length) {
            throw invalid();
        }
        for (String field : fields) {
            if (!value.has(field)) {
                throw invalid();
            }
        }
    }

    static String string(JsonNode value, int maxLength) {
        if (!value.isTextual()
                || value.textValue().isBlank()
                || value.textValue().length() > maxLength) {
            throw invalid();
        }
        return value.textValue();
    }

    static String nullableString(JsonNode value, int maxLength) {
        return value.isNull() ? null : string(value, maxLength);
    }

    static <T> List<T> list(JsonNode value, Function<JsonNode, T> decode) {
        if (!value.isArray()) {
            throw invalid();
        }
        var items = new ArrayList<T>();
        value.forEach(item -> items.add(decode.apply(item)));
        return List.copyOf(items);
    }

    static int page(JsonNode value, int pageCount) {
        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.intValue() < 1
                || value.intValue() > pageCount) {
            throw invalid();
        }
        return value.intValue();
    }

    static BusinessException invalid() {
        return new BusinessException(ErrorCode.AI_CALL_FAILED);
    }
}
