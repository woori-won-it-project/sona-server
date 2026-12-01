package com.sona.api.dispute.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

final class OpenAiDisputeEmbeddings {
    private final RestClient client;
    private final String model;
    private final int dimensions;
    private final String apiKey;

    OpenAiDisputeEmbeddings(RestClient client, String model, int dimensions, String apiKey) {
        if (!"text-embedding-3-small".equals(model) || dimensions != 1536) {
            throw new IllegalArgumentException("Dispute search requires text-embedding-3-small with 1536 dimensions");
        }
        this.client = client;
        this.model = model;
        this.dimensions = dimensions;
        this.apiKey = apiKey;
    }

    float[] embed(String queryText) {
        if (apiKey.isBlank()) {
            throw failure("EMBEDDING_KEY_MISSING");
        }
        JsonNode response;
        try {
            response = client.post()
                    .uri("/v1/embeddings")
                    .headers(headers -> headers.setBearerAuth(apiKey))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "model", model, "input", queryText, "dimensions", dimensions, "encoding_format", "float"))
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException failure) {
            throw new BusinessException(
                    ErrorCode.AI_CALL_FAILED,
                    Map.of(
                            "reason",
                            "EMBEDDING_HTTP_ERROR",
                            "upstreamStatus",
                            failure.getStatusCode().value()));
        } catch (ResourceAccessException failure) {
            boolean timeout =
                    failure.contains(HttpTimeoutException.class) || failure.contains(SocketTimeoutException.class);
            throw failure(timeout ? "EMBEDDING_TIMEOUT" : "EMBEDDING_TRANSPORT");
        } catch (RestClientException failure) {
            throw failure("EMBEDDING_INVALID_RESPONSE");
        }
        return vector(response);
    }

    private float[] vector(JsonNode response) {
        var data = response == null ? null : response.path("data");
        if (data == null || !data.isArray() || data.size() != 1) {
            throw failure();
        }
        var row = data.get(0);
        var index = row.path("index");
        var embedding = row.path("embedding");
        if (!index.isIntegralNumber()
                || !index.canConvertToInt()
                || index.intValue() != 0
                || !embedding.isArray()
                || embedding.size() != dimensions) {
            throw failure();
        }
        var result = new float[dimensions];
        boolean nonZero = false;
        for (int i = 0; i < dimensions; i++) {
            var value = embedding.get(i);
            if (!value.isNumber() || !Float.isFinite(value.floatValue())) {
                throw failure();
            }
            result[i] = value.floatValue();
            nonZero |= result[i] != 0;
        }
        if (!nonZero) {
            throw failure();
        }
        return result;
    }

    private BusinessException failure() {
        return failure("EMBEDDING_INVALID_RESPONSE");
    }

    private BusinessException failure(String reason) {
        return new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", reason));
    }
}
