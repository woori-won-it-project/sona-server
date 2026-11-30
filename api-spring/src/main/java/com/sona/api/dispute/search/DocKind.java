package com.sona.api.dispute.search;

public enum DocKind {
    CASE("C"),
    STANDARD("S"),
    DECISION("D");

    private final String prefix;

    DocKind(String prefix) {
        this.prefix = prefix;
    }

    String caseKey(String sourceKey) {
        return prefix + (sourceKey == null ? "None" : sourceKey);
    }
}
