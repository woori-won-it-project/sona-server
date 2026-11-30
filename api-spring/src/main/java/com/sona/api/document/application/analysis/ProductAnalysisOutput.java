package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.AnalysisJson.requireFields;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

final class ProductAnalysisOutput {
    private static final List<String> ARRAY_FIELDS =
            List.of("characteristics", "majorCoverages", "contractConditions", "searchTermCandidates");

    private final AnalysisJson json;

    ProductAnalysisOutput(ObjectMapper mapper) {
        json = new AnalysisJson(mapper);
    }

    ObjectNode schema() {
        var fields = json.fields();
        fields.set("productType", json.type("string"));
        ARRAY_FIELDS.forEach(field -> fields.set(field, json.array(json.type("string"))));
        return json.object(fields);
    }

    ProductAnalysis parse(String payload) {
        var root = json.read(payload);
        requireFields(
                root, "productType", "characteristics", "majorCoverages", "contractConditions", "searchTermCandidates");
        return new ProductAnalysis(
                AnalysisJson.string(root.path("productType"), Integer.MAX_VALUE),
                strings(root, "characteristics"),
                strings(root, "majorCoverages"),
                strings(root, "contractConditions"),
                strings(root, "searchTermCandidates"));
    }

    private List<String> strings(JsonNode root, String field) {
        return AnalysisJson.list(root.path(field), item -> AnalysisJson.string(item, Integer.MAX_VALUE));
    }
}
