package com.sona.api.document.application.analysis;

import com.sona.api.dispute.search.DisputeHit;
import com.sona.api.document.application.analysis.QuestionDraftOutput.CaseEvidence;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class DisputeCitationSources {
    private static final int MAX_CASE_CONTEXT_LENGTH = 600;
    private static final Pattern EXCERPT_BOUNDARY = Pattern.compile("(?U)(?<=[.!?。！？])\\s+|\\R+");

    private final Map<String, CaseEvidence> byId = new LinkedHashMap<>();
    private final String catalog;

    DisputeCitationSources(List<DisputeHit> hits) {
        var context = new StringBuilder();
        for (DisputeHit hit : hits) {
            context.append("caseKey=").append(hit.caseKey()).append("; title=").append(hit.title());
            appendCaseContext(context, "complaint", hit.complaint());
            appendCaseContext(context, "disputeIssue", hit.disputeIssue());
            appendCaseContext(context, "decisionReason", hit.decisionReason());
            context.append("\nCitable original excerpts:\n");
            if (hit.bestChunkText() != null) {
                for (String part : EXCERPT_BOUNDARY.split(hit.bestChunkText())) {
                    String quote = part.strip();
                    if (!quote.isEmpty()) {
                        String id = "E" + (byId.size() + 1);
                        byId.put(id, new CaseEvidence(hit.caseKey(), quote, hit.bestChunkId()));
                        context.append(id).append(" | ").append(quote).append('\n');
                    }
                }
            }
            context.append('\n');
        }
        catalog = context.toString();
    }

    String catalog() {
        return catalog;
    }

    CaseEvidence resolve(String id) {
        var evidence = byId.get(id);
        if (evidence == null) {
            throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", "DISPUTE_EXCERPT_ID_UNKNOWN"));
        }
        return evidence;
    }

    private static void appendCaseContext(StringBuilder context, String label, String value) {
        if (value != null && !value.isBlank()) {
            context.append('\n')
                    .append(label)
                    .append(": ")
                    .append(
                            value,
                            0,
                            value.offsetByCodePoints(
                                    0, Math.min(MAX_CASE_CONTEXT_LENGTH, value.codePointCount(0, value.length()))));
        }
    }
}
