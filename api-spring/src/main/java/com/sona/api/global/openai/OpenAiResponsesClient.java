package com.sona.api.global.openai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.llm.LlmMetrics;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.core.env.Environment;

public final class OpenAiResponsesClient implements ResponsesClient {
    private static final URI ENDPOINT = URI.create("https://api.openai.com/v1/responses");

    private final ObjectMapper mapper;
    private final HttpClient transport;
    private final String apiKey;
    private final LlmMetrics metrics; // 없으면(null) 메트릭을 남기지 않는다

    public OpenAiResponsesClient(ObjectMapper mapper, Environment environment) {
        this(mapper, environment, null);
    }

    public OpenAiResponsesClient(ObjectMapper mapper, Environment environment, LlmMetrics metrics) {
        this(mapper, HttpClient.newHttpClient(), environment.getRequiredProperty("OPENAI_API_KEY"), metrics);
    }

    OpenAiResponsesClient(ObjectMapper mapper, HttpClient transport, String apiKey) {
        this(mapper, transport, apiKey, null);
    }

    OpenAiResponsesClient(ObjectMapper mapper, HttpClient transport, String apiKey, LlmMetrics metrics) {
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("OPENAI_API_KEY is empty");
        }
        this.mapper = mapper;
        this.transport = transport;
        this.apiKey = apiKey;
        this.metrics = metrics;
    }

    /** sona.llm.calls·tokens·cost.usd 를 남긴다. prompt 태그는 고정 상수인 schemaName (예: review_product_analysis) */
    /** 위 메트릭과 함께, 요청에 usage 가 실려 있으면 호출 수와 input·output·reasoning 토큰을 그 작업 건에 더한다 */
    @Override
    public Result respond(Request request) {
        long started = System.nanoTime();
        long[] tokens = new long[3]; // [input, output, reasoning]
        Result result = send(request, tokens);
        var usage = request.usage();
        if (usage != null) {
            usage.addCall();
            usage.addTokens(tokens[0], tokens[1], tokens[2]);
        }
        if (metrics != null) {
            metrics.record(
                    "openai",
                    request.model(),
                    request.schemaName(),
                    result instanceof Completed ? LlmMetrics.SUCCESS : LlmMetrics.FAILURE,
                    Duration.ofNanos(System.nanoTime() - started),
                    tokens[0],
                    tokens[1]);
        }
        return result;
    }

    private Result send(Request request, long[] tokens) {
        var builder = HttpRequest.newBuilder(ENDPOINT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(encode(request).toString()));
        var timeout = request.timeout();
        if (timeout != null) {
            builder.timeout(timeout);
        }
        var pending = transport.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString());
        try {
            var response = timeout == null ? pending.get() : pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return new HttpFailure(response.statusCode());
            }
            readUsage(response.body(), tokens);
            return decode(response.body());
        } catch (TimeoutException failure) {
            pending.cancel(true);
            return Failure.TIMEOUT;
        } catch (InterruptedException failure) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            return Failure.INTERRUPTED;
        } catch (ExecutionException failure) {
            return failure.getCause() instanceof HttpTimeoutException ? Failure.TIMEOUT : Failure.TRANSPORT;
        }
    }

    private JsonNode encode(Request request) {
        var body = mapper.createObjectNode();
        body.put("model", request.model());
        body.put("instructions", request.instructions());
        body.put("store", false);
        if (request.reasoningEffort() != null && !request.reasoningEffort().isBlank()) {
            body.putObject("reasoning").put("effort", request.reasoningEffort().strip());
        }
        var user = body.putArray("input").addObject();
        user.put("role", "user");
        var content = user.putArray("content");
        for (Content item : request.content()) {
            var part = content.addObject();
            switch (item) {
                case Text text -> part.put("type", "input_text").put("text", text.text());
                case Pdf pdf ->
                    part.put("type", "input_file")
                            .put("filename", pdf.filename())
                            .put(
                                    "file_data",
                                    "data:application/pdf;base64,"
                                            + Base64.getEncoder().encodeToString(pdf.bytes()));
            }
        }
        body.putObject("text")
                .putObject("format")
                .put("type", "json_schema")
                .put("name", request.schemaName())
                .put("strict", true)
                .set("schema", request.schema());
        return body;
    }

    /** 응답의 usage.input_tokens·output_tokens. 응답이 잘리거나(incomplete) 거절돼도 쓴 토큰은 비용에 넣는다 */
    private void readUsage(String body, long[] tokens) {
        try {
            JsonNode usage = mapper.readTree(body).path("usage");
            tokens[0] = usage.path("input_tokens").asLong(0);
            tokens[1] = usage.path("output_tokens").asLong(0);
            tokens[2] =
                    usage.path("output_tokens_details").path("reasoning_tokens").asLong(0); // output 에 포함된 양
        } catch (JsonProcessingException ignored) {
            // 응답 해석 실패는 decode 가 INVALID_RESPONSE 로 알린다
        }
    }

    private Result decode(String body) {
        try {
            JsonNode response = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(body);
            return switch (response.path("status").asText()) {
                case "completed" -> decodeOutput(response.path("output"));
                case "incomplete" ->
                    new Incomplete(
                            response.path("incomplete_details").path("reason").asText());
                case "failed", "cancelled" -> Failure.RESPONSE_FAILED;
                default -> Failure.INVALID_RESPONSE;
            };
        } catch (JsonProcessingException failure) {
            return Failure.INVALID_RESPONSE;
        }
    }

    private Result decodeOutput(JsonNode output) {
        if (!output.isArray()) {
            return Failure.INVALID_RESPONSE;
        }
        String json = null;
        for (JsonNode item : output) {
            if ("reasoning".equals(item.path("type").asText())) {
                continue;
            }
            if (!"message".equals(item.path("type").asText())
                    || !"assistant".equals(item.path("role").asText())
                    || !"completed".equals(item.path("status").asText())
                    || !item.path("content").isArray()) {
                return Failure.INVALID_RESPONSE;
            }
            for (JsonNode part : item.path("content")) {
                if ("refusal".equals(part.path("type").asText())) {
                    return new Refused();
                }
                if (json != null
                        || !"output_text".equals(part.path("type").asText())
                        || !part.path("text").isTextual()
                        || part.path("text").textValue().isBlank()) {
                    return Failure.INVALID_RESPONSE;
                }
                json = part.path("text").textValue();
            }
        }
        return json == null ? Failure.INVALID_RESPONSE : new Completed(json);
    }
}
