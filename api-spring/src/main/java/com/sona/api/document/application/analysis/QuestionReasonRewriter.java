package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.AnalysisJson.requireFields;
import static com.sona.api.document.application.analysis.AnalysisJson.string;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Draft;
import com.sona.api.global.openai.ResponsesClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QuestionReasonRewriter {
    static final String SCHEMA_NAME = "review_question_reasons";
    private static final Logger log = LoggerFactory.getLogger(QuestionReasonRewriter.class);
    private static final int MAX_REASON_LENGTH = 600;
    private final AnalysisJson json;
    private final ObjectMapper mapper;
    private final ResponsesClient client;
    private final String instructions = AnalysisPrompt.read("review_question_reasons_v1.md");

    QuestionReasonRewriter(ObjectMapper mapper, ResponsesClient client) {
        this.json = new AnalysisJson(mapper);
        this.mapper = mapper;
        this.client = client;
    }

    List<Draft> rewrite(long reviewId, String model, Duration timeout, List<Draft> drafts) {
        try {
            var input = json.fields();
            var fields = json.fields();
            String[] ids = new String[drafts.size()];
            for (int i = 0; i < drafts.size(); i++) {
                var draft = drafts.get(i);
                String id = "Q" + (i + 1);
                ids[i] = id;
                fields.set(id, json.type("string"));
                var question = input.putObject(id)
                        .put("type", draft.sourceType().name())
                        .put("question", draft.text())
                        .put("originalReason", draft.generationReason());
                question.set("options", mapper.valueToTree(draft.options()));
                question.set("termsEvidence", mapper.valueToTree(draft.termsEvidence()));
                question.set("productGuideEvidence", mapper.valueToTree(draft.productGuideEvidence()));
                question.set(
                        "caseEvidence",
                        mapper.valueToTree(draft.caseEvidence().stream()
                                .map(QuestionDraftOutput.CaseEvidence::quote)
                                .toList()));
            }
            var response = client.respond(new ResponsesClient.Request(
                    model,
                    instructions,
                    List.of(new ResponsesClient.Text(input.toString())),
                    SCHEMA_NAME,
                    json.object(fields),
                    timeout));
            if (!(response instanceof ResponsesClient.Completed completed)) {
                log.info(
                        "Review reason rewrite fallback: reviewId={}, outcome={}",
                        reviewId,
                        switch (response) {
                            case ResponsesClient.HttpFailure http -> "HTTP_" + http.statusCode();
                            case ResponsesClient.Failure failure -> failure.name();
                            case null -> "MISSING_RESPONSE";
                            default -> response.getClass().getSimpleName();
                        });
                return drafts;
            }

            var rewritten = json.read(completed.json());
            requireFields(rewritten, ids);
            var result = new ArrayList<Draft>(drafts.size());
            for (int i = 0; i < drafts.size(); i++) {
                var draft = drafts.get(i);
                result.add(new Draft(
                        draft.sourceType(),
                        draft.text(),
                        string(rewritten.get(ids[i]), MAX_REASON_LENGTH).strip(),
                        draft.options(),
                        draft.caseEvidence(),
                        draft.termsEvidence(),
                        draft.productGuideEvidence()));
            }
            return List.copyOf(result);
        } catch (RuntimeException failure) {
            log.warn(
                    "Review reason rewrite fallback: reviewId={}, errorType={}",
                    reviewId,
                    failure.getClass().getSimpleName());
            return drafts;
        }
    }
}
