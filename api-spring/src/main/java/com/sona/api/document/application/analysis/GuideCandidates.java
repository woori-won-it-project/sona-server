package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;

final class GuideCandidates {
    private final ObjectMapper mapper;
    private final PdfWindowOutput output;

    GuideCandidates(ObjectMapper mapper) {
        this.mapper = mapper;
        this.output = new PdfWindowOutput(mapper);
    }

    ObjectNode schema() {
        var fields = mapper.createObjectNode();
        fields.putObject("text").put("type", "string");
        fields.putObject("startPage").put("type", "integer");
        fields.putObject("endPage").put("type", "integer");
        return output.schema("passages", fields);
    }

    List<Candidate> parse(String json, int pagesInWindow) {
        var candidates = new ArrayList<Candidate>();
        for (var row : output.rows(json, "passages")) {
            if (!row.isObject() || row.size() != 3) {
                throw PdfWindowOutput.invalid();
            }
            var text = PdfWindowOutput.string(row.path("text"), Integer.MAX_VALUE);
            var pages = PdfWindowOutput.pages(row, pagesInWindow);
            candidates.add(new Candidate(text, pages.start(), pages.end()));
        }
        return List.copyOf(candidates);
    }

    record Candidate(String text, int startPage, int endPage) {}
}
