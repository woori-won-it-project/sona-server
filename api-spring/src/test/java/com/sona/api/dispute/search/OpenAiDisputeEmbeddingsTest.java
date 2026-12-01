package com.sona.api.dispute.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.net.http.HttpTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class OpenAiDisputeEmbeddingsTest {
    private static final String MODEL = "text-embedding-3-small";
    private static final int DIMENSIONS = 1536;
    private static final String ENDPOINT = "https://example.invalid/v1/embeddings";
    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://example.invalid");
    private final MockRestServiceServer http =
            MockRestServiceServer.bindTo(builder).build();
    private final OpenAiDisputeEmbeddings client =
            new OpenAiDisputeEmbeddings(builder.build(), MODEL, DIMENSIONS, "fixture");

    @Test
    void sendsOnlyTheRequestedTextWithTheExistingModelAndDimensions() {
        http.expect(requestTo(ENDPOINT))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer fixture"))
                .andExpect(content().json("""
                        {"model":"text-embedding-3-small","input":"보험 분쟁 질의","dimensions":1536,"encoding_format":"float"}
                        """))
                .andRespond(withSuccess(embed("0.25" + ",0".repeat(1535)), MediaType.APPLICATION_JSON));
        float[] result = client.embed("보험 분쟁 질의");
        assertThat(result).hasSize(DIMENSIONS);
        assertThat(result[0]).isEqualTo(0.25f);
        http.verify();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"data\":[]}",
                "{\"data\":[{},{}]}",
                "{\"data\":[{\"embedding\":[1]}]}",
                "{\"data\":[{\"index\":0,\"embedding\":[1]}]}"
            })
    void rejectsMalformedResponseEnvelope(String response) {
        respondAndReject(response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e100", "\"1\"", "null", "0"})
    void rejectsNonNumericNonFiniteOrZeroVectorsAtTheRightDimension(String first) {
        respondAndReject(embed(first + ",0".repeat(1535)));
    }

    @Test
    void reportsHttpFailureAndMissingKeyWithoutAnotherHttpCall() {
        http.expect(requestTo(ENDPOINT)).andRespond(withServerError());
        assertThatThrownBy(() -> client.embed("fixture"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails())
                                .containsEntry("reason", "EMBEDDING_HTTP_ERROR")
                                .containsEntry("upstreamStatus", 500));
        http.verify();
        assertAiFailure(new OpenAiDisputeEmbeddings(builder.build(), MODEL, DIMENSIONS, ""));
    }

    @Test
    void preservesTheReadTimeoutCauseAsASafeReason() {
        http.expect(requestTo(ENDPOINT)).andRespond(request -> {
            throw new HttpTimeoutException("fixture timed out");
        });
        assertThatThrownBy(() -> client.embed("fixture"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails()).containsEntry("reason", "EMBEDDING_TIMEOUT"));
        http.verify();
    }

    private void respondAndReject(String response) {
        http.expect(requestTo(ENDPOINT)).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        assertAiFailure(client);
        http.verify();
    }

    private void assertAiFailure(OpenAiDisputeEmbeddings adapter) {
        assertThatThrownBy(() -> adapter.embed("fixture"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED));
    }

    private String embed(String elements) {
        return "{\"data\":[{\"index\":0,\"embedding\":[" + elements + "]}]}";
    }
}
