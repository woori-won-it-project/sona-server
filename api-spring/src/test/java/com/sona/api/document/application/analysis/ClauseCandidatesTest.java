package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClauseCandidatesTest {
    private final ClauseCandidates candidates = new ClauseCandidates(new ObjectMapper());

    @Test
    void acceptsExactShapeAndNullableTitle() {
        assertThat(candidates.parse("""
                        {"clauses":[{"number":"제1조","title":null,"text":"제1조 원문","startPage":1,"endPage":2}]}
                        """, 2))
                .containsExactly(new ClauseCandidates.Candidate("제1조", null, "제1조 원문", 1, 2));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "null",
                "{\"clauses\":[]} {}",
                "{\"clauses\":[],\"clauses\":[]}",
                "{\"clauses\":[],\"extra\":true}",
                "{\"clauses\":[{\"number\":\"1\",\"text\":\"A\",\"startPage\":1,\"endPage\":1}]}",
                "{\"clauses\":[{\"number\":\"1\",\"title\":null,\"text\":\"A\",\"startPage\":\"1\",\"endPage\":1}]}",
                "{\"clauses\":[{\"number\":\"1\",\"title\":null,\"text\":\"A\",\"startPage\":1.0,\"endPage\":1}]}",
                "{\"clauses\":[{\"number\":\"1\",\"title\":null,\"text\":\"A\",\"startPage\":1,\"endPage\":4294967297}]}",
                "{\"clauses\":[{\"number\":\"1\",\"title\":null,\"text\":\"A\",\"startPage\":2,\"endPage\":1}]}",
                "{\"clauses\":[{\"number\":\"1\",\"title\":null,\"text\":\"A\",\"startPage\":1,\"endPage\":3}]}"
            })
    void rejectsInvalidOrCoercedOutput(String json) {
        assertThatThrownBy(() -> candidates.parse(json, 2))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
    }
}
