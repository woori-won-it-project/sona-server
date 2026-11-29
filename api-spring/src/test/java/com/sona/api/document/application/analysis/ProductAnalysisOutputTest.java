package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.error.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProductAnalysisOutputTest {
    private final ProductAnalysisOutput output = new ProductAnalysisOutput(new ObjectMapper());

    @Test
    void permitsAnEmptyCandidateArrayWithoutInventingTerms() {
        var parsed = output.parse("""
                {"productType":"Term","characteristics":[],"majorCoverages":[],
                 "contractConditions":[],"searchTermCandidates":[]}
                """);
        assertThat(parsed.searchTermCandidates()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "null",
                "",
                "[]",
                "{\"productType\":\"A\",\"productType\":\"B\"}",
                "{\"productType\":\"A\",\"characteristics\":[],\"majorCoverages\":[],\"contractConditions\":[],\"searchTermCandidates\":[2]}",
                "{\"productType\":\"A\",\"characteristics\":[],\"majorCoverages\":[],\"contractConditions\":[],\"searchTermCandidates\":[\"  \"]}",
                "{\"productType\":\"A\",\"characteristics\":[],\"majorCoverages\":[],\"contractConditions\":[],\"searchTermCandidates\":[],\"extra\":true}",
                "{\"productType\":\"A\",\"characteristics\":[],\"majorCoverages\":[],\"contractConditions\":[],\"searchTermCandidates\":[]}{}"
            })
    void rejectsMalformedOrUnexpectedFields(String payload) {
        assertThatThrownBy(() -> output.parse(payload)).isInstanceOf(BusinessException.class);
    }
}
