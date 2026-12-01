package com.sona.api.global.openai;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

@FunctionalInterface
public interface ResponsesClient {
    Result respond(Request request);

    /** A null timeout leaves the request deadline unset. */
    record Request(
            String model,
            String instructions,
            List<Content> content,
            String schemaName,
            ObjectNode schema,
            Duration timeout) {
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
