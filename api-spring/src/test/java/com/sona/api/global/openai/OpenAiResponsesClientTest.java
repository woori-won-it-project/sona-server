package com.sona.api.global.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.llm.LlmMetrics;
import com.sona.api.global.openai.ResponsesClient.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

class OpenAiResponsesClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient transport = mock(HttpClient.class);
    private final OpenAiResponsesClient client = new OpenAiResponsesClient(mapper, transport, "test-key");
    private final Request request = new Request(
            "test-model",
            "developer instruction",
            List.of(new Text("user message"), new Pdf("terms.pdf", new byte[] {1, 2, 3})),
            "clauses",
            mapper.createObjectNode().put("type", "object"),
            Duration.ofSeconds(2));

    @Test
    void sendsStrictSchemaAndInlinePdfWithSeparateInstructions() throws Exception {
        response(200, """
                {"status":"completed","output":[{"type":"reasoning"},
                  {"type":"message","role":"assistant","status":"completed",
                   "content":[{"type":"output_text","text":"{}"}]}]}
                """);
        assertThat(client.respond(request)).isEqualTo(new Completed("{}"));

        var sent = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).<String>sendAsync(sent.capture(), any());
        assertThat(sent.getValue().timeout()).contains(Duration.ofSeconds(2));
        assertThat(sent.getValue().headers().firstValue("Authorization")).contains("Bearer test-key");
        var body = mapper.readTree(readBody(sent.getValue()));
        assertThat(body.path("model").textValue()).isEqualTo("test-model");
        assertThat(body.path("instructions").textValue()).isEqualTo("developer instruction");
        assertThat(body.path("store").booleanValue()).isFalse();
        assertThat(body.at("/input/0/role").textValue()).isEqualTo("user");
        assertThat(body.at("/input/0/content/0/text").textValue()).isEqualTo("user message");
        assertThat(body.at("/input/0/content/1/type").textValue()).isEqualTo("input_file");
        assertThat(body.at("/input/0/content/1/file_data").textValue()).isEqualTo("data:application/pdf;base64,AQID");
        assertThat(body.at("/text/format/strict").booleanValue()).isTrue();
        assertThat(body.at("/text/format/schema")).isEqualTo(request.schema());
    }

    @Test
    void distinguishesRefusalIncompleteAndHttpFailure() {
        response(200, """
                {"status":"completed","output":[{"type":"message","role":"assistant","status":"completed",
                "content":[{"type":"refusal","refusal":"declined"}]}]}
                """);
        assertThat(client.respond(request)).isEqualTo(new Refused());
        response(200, """
                {"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}
                """);
        assertThat(client.respond(request)).isEqualTo(new Incomplete("max_output_tokens"));
        response(429, "body intentionally ignored");
        assertThat(client.respond(request)).isEqualTo(new HttpFailure(429));
    }

    @Test
    void rejectsMalformedOrAmbiguousResponses() {
        response(200, """
                {"status":"completed","status":"failed"}
                """);
        assertThat(client.respond(request)).isEqualTo(Failure.INVALID_RESPONSE);
        response(200, """
                {"status":"completed","output":[{"type":"message","role":"assistant","status":"completed",
                "content":[{"type":"output_text","text":"{}"},{"type":"output_text","text":"{}"}]}]}
                """);
        assertThat(client.respond(request)).isEqualTo(Failure.INVALID_RESPONSE);
    }

    @Test
    void leavesTheHttpRequestWithoutADeadlineWhenNoTimeoutIsSpecified() {
        response(200, """
                {"status":"completed","output":[{"type":"message","role":"assistant","status":"completed",
                "content":[{"type":"output_text","text":"{}"}]}]}
                """);
        var unlimited = new Request(
                request.model(),
                request.instructions(),
                request.content(),
                request.schemaName(),
                request.schema(),
                null);
        assertThat(client.respond(unlimited)).isEqualTo(new Completed("{}"));
        var sent = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).<String>sendAsync(sent.capture(), any());
        assertThat(sent.getValue().timeout()).isEmpty();
    }

    @Test
    void cancelsTransportWhenTheRequestDeadlineExpires() {
        var pending = new CompletableFuture<HttpResponse<String>>();
        when(transport.<String>sendAsync(any(), any())).thenReturn(pending);
        var shortRequest = new Request(
                request.model(),
                request.instructions(),
                request.content(),
                request.schemaName(),
                request.schema(),
                Duration.ofMillis(10));
        assertThat(client.respond(shortRequest)).isEqualTo(Failure.TIMEOUT);
        assertThat(pending).isCancelled();
    }

    @SuppressWarnings("unchecked")
    @Test
    void recordsCallAndTokenMetricsWithSchemaNameAsPrompt() {
        var registry = new SimpleMeterRegistry();
        var metered = new OpenAiResponsesClient(
                mapper, transport, "test-key", new LlmMetrics(registry, new MockEnvironment()));
        response(200, """
                {"status":"completed","usage":{"input_tokens":120,"output_tokens":30},
                 "output":[{"type":"message","role":"assistant","status":"completed",
                   "content":[{"type":"output_text","text":"{}"}]}]}
                """);

        assertThat(metered.respond(request)).isEqualTo(new Completed("{}"));

        assertThat(registry.get("sona.llm.calls")
                        .tags("provider", "openai", "model", "test-model", "prompt", "clauses", "outcome", "success")
                        .timer()
                        .count())
                .isEqualTo(1);
        assertThat(registry.get("sona.llm.tokens")
                        .tags("type", "input")
                        .counter()
                        .count())
                .isEqualTo(120);
        assertThat(registry.get("sona.llm.tokens")
                        .tags("type", "output")
                        .counter()
                        .count())
                .isEqualTo(30);
    }

    @Test
    void addsCallsAndInputOutputReasoningTokensToTheGivenUsage() {
        response(200, """
                {"status":"completed","usage":{"input_tokens":120,"output_tokens":30,
                  "output_tokens_details":{"reasoning_tokens":12}},
                 "output":[{"type":"message","role":"assistant","status":"completed",
                   "content":[{"type":"output_text","text":"{}"}]}]}
                """);
        var usage = new ResponsesUsage();

        client.respond(request.withUsage(usage));
        client.respond(request.withUsage(usage));

        assertThat(usage.snapshot()).isEqualTo(new ResponsesUsage.Snapshot(2, 240, 60, 24));
    }

    @Test
    void usageIsExactWhenManyThreadsAddAtOnce() throws Exception {
        var usage = new ResponsesUsage();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 400; i++) {
                pool.submit(() -> {
                    usage.addCall();
                    usage.addTokens(3, 2, 1);
                });
            }
        }
        assertThat(usage.snapshot()).isEqualTo(new ResponsesUsage.Snapshot(400, 1200, 800, 400));
    }

    @Test
    void sendsReasoningEffortOnlyWhenSet() throws Exception {
        response(200, """
                {"status":"completed","output":[{"type":"message","role":"assistant","status":"completed",
                   "content":[{"type":"output_text","text":"{}"}]}]}
                """);
        client.respond(request);
        client.respond(request.withReasoningEffort("low"));

        var sent = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport, org.mockito.Mockito.times(2)).<String>sendAsync(sent.capture(), any());
        assertThat(mapper.readTree(readBody(sent.getAllValues().get(0))).has("reasoning"))
                .isFalse();
        assertThat(mapper.readTree(readBody(sent.getAllValues().get(1)))
                        .at("/reasoning/effort")
                        .textValue())
                .isEqualTo("low");
    }

    private void response(int statusCode, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body);
        when(transport.<String>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
    }

    private byte[] readBody(HttpRequest request) throws Exception {
        var bytes = new ByteArrayOutputStream();
        var result = new CompletableFuture<byte[]>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            public void onNext(ByteBuffer buffer) {
                var chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }

            public void onError(Throwable failure) {
                result.completeExceptionally(failure);
            }

            public void onComplete() {
                result.complete(bytes.toByteArray());
            }
        });
        return result.get(2, TimeUnit.SECONDS);
    }
}
