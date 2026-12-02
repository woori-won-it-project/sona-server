package com.sona.api.global.openai;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

@FunctionalInterface
public interface ResponsesClient {
    Result respond(Request request);

    /**
     * A null timeout leaves the request deadline unset.
     *
     * <p>usage: 이 호출을 기록할 작업 한 건(예: 문서 분석 한 번)의 호출 수·토큰 누적기. null 이면 기록하지 않는다.
     * {@link OpenAiResponsesClient} 가 응답의 usage 를 더한다. 인터페이스를 메서드 하나로 두려고 요청에 싣는다 (가짜 클라이언트가 그대로 동작)
     */
    record Request(
            String model,
            String instructions,
            List<Content> content,
            String schemaName,
            ObjectNode schema,
            Duration timeout,
            ResponsesUsage usage,
            String reasoningEffort) {
        public Request(
                String model,
                String instructions,
                List<Content> content,
                String schemaName,
                ObjectNode schema,
                Duration timeout) {
            this(model, instructions, content, schemaName, schema, timeout, null, null);
        }

        public Request(
                String model,
                String instructions,
                List<Content> content,
                String schemaName,
                ObjectNode schema,
                Duration timeout,
                ResponsesUsage usage) {
            this(model, instructions, content, schemaName, schema, timeout, usage, null);
        }

        public Request withUsage(ResponsesUsage usage) {
            return new Request(model, instructions, content, schemaName, schema, timeout, usage, reasoningEffort);
        }

        /** reasoning.effort (예: none, low, medium). 비어 있으면 보내지 않아 모델 기본값을 쓴다 */
        public Request withReasoningEffort(String reasoningEffort) {
            return new Request(model, instructions, content, schemaName, schema, timeout, usage, reasoningEffort);
        }

        public Request {
            if (model.isBlank() || instructions.isBlank() || schemaName.isBlank() || content.isEmpty()) {
                throw new IllegalArgumentException("Responses request is missing required input");
            }
            content = List.copyOf(content);
            schema = Objects.requireNonNull(schema).deepCopy();
            if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
                throw new IllegalArgumentException("Responses request timeout must be positive");
            }
        }
    }

    sealed interface Content permits Text, Pdf {}

    record Text(String text) implements Content {
        public Text {
            Objects.requireNonNull(text);
        }
    }

    record Pdf(String filename, byte[] bytes) implements Content {
        public Pdf {
            if (filename.isBlank() || bytes.length == 0) {
                throw new IllegalArgumentException("PDF request content is empty");
            }
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    sealed interface Result permits Completed, Incomplete, Refused, HttpFailure, Failure {}

    record Completed(String json) implements Result {}

    record Incomplete(String reason) implements Result {}

    record Refused() implements Result {}

    record HttpFailure(int statusCode) implements Result {}

    enum Failure implements Result {
        TIMEOUT,
        INTERRUPTED,
        TRANSPORT,
        INVALID_RESPONSE,
        RESPONSE_FAILED
    }
}
