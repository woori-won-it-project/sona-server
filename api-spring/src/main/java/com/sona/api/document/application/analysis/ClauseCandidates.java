package com.sona.api.document.application.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;

final class ClauseCandidates {
    private final ObjectMapper mapper;
    private final PdfWindowOutput output;

    ClauseCandidates(ObjectMapper mapper) {
        this.mapper = mapper;
        this.output = new PdfWindowOutput(mapper);
    }

    ObjectNode schema() {
        var fields = mapper.createObjectNode();
        fields.putObject("number").put("type", "string");
        fields.putObject("title").putArray("type").add("string").add("null");
        fields.putObject("text").put("type", "string");
        fields.putObject("startPage").put("type", "integer");
        fields.putObject("endPage").put("type", "integer");
        return output.schema("clauses", fields);
    }

    List<Candidate> parse(String json, int pagesInWindow) {
        var candidates = new ArrayList<Candidate>();
        for (var row : output.rows(json, "clauses")) {
            if (!row.isObject() || row.size() != 5) {
                throw PdfWindowOutput.invalid();
            }
            var number = PdfWindowOutput.string(row.path("number"), 50);
            var title = row.path("title").isNull() ? null : PdfWindowOutput.string(row.path("title"), 255);
            var text = PdfWindowOutput.string(row.path("text"), Integer.MAX_VALUE);
            var pages = PdfWindowOutput.pages(row, pagesInWindow);
            candidates.add(new Candidate(number, title, text, pages.start(), pages.end()));
        }
        return List.copyOf(candidates);
    }

    record Candidate(String number, String title, String text, int startPage, int endPage) {}
}
