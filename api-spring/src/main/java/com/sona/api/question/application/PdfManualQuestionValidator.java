package com.sona.api.question.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;

final class PdfManualQuestionValidator implements ManualQuestionValidator {
    private static final Logger log = LoggerFactory.getLogger(PdfManualQuestionValidator.class);
    private static final String SCHEMA_NAME = "manual_question_pdf_validation_v5";
    private static final int MAX_PDF_BYTES = 20 * 1024 * 1024;
    private static final int MAX_CITATIONS = 8;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern REPEATED_KOREAN_SPACES = Pattern.compile("(?<=[가-힣]) {2,}(?=[가-힣])");
    private static final Pattern QUESTION_ENDING_TYPO =
            Pattern.compile("(?<![\\p{L}\\p{N}])(지급|보장|포함|적용|청구)됍니까(?=\\??\\z)");
    private static final Pattern QUESTION_ENDING_SPACING = Pattern.compile("(?<![\\p{L}\\p{N}])받을 *수 *있나요(?=\\??\\z)");
    private static final Pattern CANCELLATION_SPACING =
            Pattern.compile("(?<![\\p{L}\\p{N}])(해약|해지)시(?=\\s|[에도는]|[.!?,]|$)");
    private static final Pattern STANDALONE_ARITHMETIC = Pattern.compile(
            "\\d+(?:\\.\\d+)?(?:\\s*[+×÷*/−-]\\s*\\d+(?:\\.\\d+)?)+(?:\\s*(?:은|는|얼마(?:인가요|입니까)?))?\\s*[?？.]?");
    private static final List<String> REJECTION_REASONS = List.of(
            "PRODUCT_UNRELATED",
            "NOT_NUMERIC_ANSWERABLE",
            "INSUFFICIENT_TERMS_BASIS",
            "INSTRUCTION_LIKE_INPUT",
            "AMBIGUOUS_WORDING");
    private static final String MISSING_TERMS = "REQUIRED_TERMS_MISSING";

    private final DocumentStorage storage;
    private final ResponsesClient client;
    private final ObjectMapper mapper;
    private final String model;
    private final Duration timeout;
    private final String instructions;
    private final ObjectNode schema;

    PdfManualQuestionValidator(
            DocumentStorage storage, ResponsesClient client, ObjectMapper mapper, String model, Duration timeout)
            throws IOException {
        this.storage = storage;
        this.client = client;
        this.mapper = mapper;
        this.model = model;
        this.timeout = timeout;
        var resource = new ClassPathResource("prompts/" + SCHEMA_NAME + ".md");
        this.instructions = resource.getContentAsString(StandardCharsets.UTF_8);
        this.schema = createSchema();
    }

    @Override
    public void validate(String questionText, String termsKey, boolean suggestCorrection) {
        if (STANDALONE_ARITHMETIC
                .matcher(
                        Normalizer.normalize(questionText, Normalizer.Form.NFKC).strip())
                .matches()) {
            throw rejected("PRODUCT_UNRELATED");
        }
        byte[] original = readOriginal(termsKey);
        try (var pdf = Loader.loadPDF(original)) {
            if (pdf.getNumberOfPages() == 0 || pdf.isEncrypted()) {
                throw unavailable("UNREADABLE_TERMS");
            }
            var question = mapper.createObjectNode()
                    .put("questionText", questionText)
                    .put("suggestCorrection", suggestCorrection);
            var request = new ResponsesClient.Request(
                    model,
                    instructions,
                    List.of(
                            new ResponsesClient.Text(question.toString()),
                            new ResponsesClient.Pdf("terms.pdf", original)),
                    SCHEMA_NAME,
                    schema,
                    timeout);
            var response = respond(request);
            if (!(response instanceof ResponsesClient.Completed completed)) {
                throw providerFailure(response);
            }
            checkDecision(pdf, completed.json(), questionText, suggestCorrection);
        } catch (IOException failure) {
            throw unavailable("UNREADABLE_TERMS");
        }
    }

    private byte[] readOriginal(String termsKey) {
        try (var stream = storage.get(termsKey).orElseThrow(() -> unavailable("TERMS_OBJECT_MISSING"))) {
            var bytes = stream.readNBytes(MAX_PDF_BYTES + 1);
            if (bytes.length == 0 || bytes.length > MAX_PDF_BYTES) {
                throw unavailable(bytes.length == 0 ? "UNREADABLE_TERMS" : "TERMS_SIZE_LIMIT");
            }
            return bytes;
        } catch (IOException failure) {
            throw new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", "TERMS_READ_FAILED"));
        }
    }

    private ResponsesClient.Result respond(ResponsesClient.Request request) {
        try {
            return client.respond(request);
        } catch (RuntimeException failure) {
            throw failed("UPSTREAM_TRANSPORT");
        }
    }

    private void checkDecision(PDDocument pdf, String json, String questionText, boolean suggestCorrection) {
        JsonNode decision;
        try {
            decision = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(json == null ? "" : json);
        } catch (IOException failure) {
            throw invalidResponse();
        }
        var verdict = decision.path("verdict");
        var reason = decision.path("reason");
        var citations = decision.path("citations");
        var suggestion = decision.path("suggestedQuestionText");
        if (!decision.isObject()
                || decision.size() != 4
                || !verdict.isTextual()
                || !citations.isArray()
                || (!suggestion.isNull()
                        && (!suggestion.isTextual() || suggestion.textValue().isBlank()))) {
            throw invalidResponse();
        }
        switch (verdict.textValue()) {
            case "ACCEPT" -> {
                if (!reason.isNull()) {
                    throw invalidResponse();
                }
                verifyCitations(pdf, citations);
                String corrected = safeCorrection(questionText);
                if (suggestCorrection
                        && !questionText.equals(corrected)
                        && (suggestion.isNull() || corrected.equals(suggestion.textValue()))) {
                    throw new BusinessException(
                            ErrorCode.QUESTION_CORRECTION_CONFIRMATION_REQUIRED,
                            Map.of("suggestedQuestionText", corrected));
                }
            }
            case "REJECT" -> {
                if (!reason.isTextual()
                        || !REJECTION_REASONS.contains(reason.textValue())
                        || !citations.isEmpty()
                        || !suggestion.isNull()) {
                    throw invalidResponse();
                }
                throw rejected(reason.textValue());
            }
            case "CONTEXT_INSUFFICIENT" -> {
                if (!MISSING_TERMS.equals(reason.textValue()) || !suggestion.isNull()) {
                    throw invalidResponse();
                }
                verifyCitations(pdf, citations);
                throw unavailable(MISSING_TERMS);
            }
            default -> throw invalidResponse();
        }
    }

    private String safeCorrection(String original) {
        // Require the proposed text to match conservative, server-reviewed surface edits.
        var normalizedSpaces = REPEATED_KOREAN_SPACES.matcher(original).replaceAll(" ");
        var correctedEnding = QUESTION_ENDING_TYPO.matcher(normalizedSpaces).replaceFirst("$1됩니까");
        var expected = QUESTION_ENDING_SPACING.matcher(correctedEnding).replaceFirst("받을 수 있나요");
        return CANCELLATION_SPACING.matcher(expected).replaceAll("$1 시");
    }

    private void verifyCitations(PDDocument pdf, JsonNode citations) {
        if (citations.isEmpty() || citations.size() > MAX_CITATIONS) {
            throw invalidResponse();
        }
        Map<Integer, String> pages = new HashMap<>();
        Map<Integer, String> allPages = null;
        Set<Citation> checked = new HashSet<>();
        for (var citation : citations) {
            var page = citation.path("page");
            var quote = citation.path("quote");
            if (!citation.isObject()
                    || citation.size() != 2
                    || !page.isIntegralNumber()
                    || !page.canConvertToInt()
                    || page.intValue() < 1
                    || page.intValue() > pdf.getNumberOfPages()
                    || !quote.isTextual()
                    || quote.textValue().length() > 500) {
                throw invalidResponse();
            }
            var normalized = normalize(quote.textValue());
            if (normalized.length() < 12) {
                throw invalidResponse();
            }
            int physicalPage = page.intValue();
            if (!pages.computeIfAbsent(physicalPage, number -> extractPage(pdf, number))
                    .contains(normalized)) {
                if (allPages == null) {
                    allPages = extractAllPages(pdf);
                }
                var matchingPages = allPages.entrySet().stream()
                        .filter(entry -> entry.getValue().contains(normalized))
                        .map(Map.Entry::getKey)
                        .limit(2)
                        .toList();
                if (matchingPages.size() != 1) {
                    throw failed("SOURCE_CITATION_UNVERIFIED");
                }
                physicalPage = matchingPages.getFirst();
            }
            if (!checked.add(new Citation(physicalPage, normalized))) {
                throw invalidResponse();
            }
        }
    }

    private String extractPage(PDDocument pdf, int page) {
        try {
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            stripper.setShouldSeparateByBeads(false);
            stripper.setStartPage(page);
            stripper.setEndPage(page);
            return normalize(stripper.getText(pdf));
        } catch (IOException failure) {
            throw unavailable("UNREADABLE_TERMS");
        }
    }

    private Map<Integer, String> extractAllPages(PDDocument pdf) {
        var pages = new HashMap<Integer, String>();
        var buffer = new StringWriter();
        try {
            var stripper = new PDFTextStripper() {
                @Override
                public void processPage(PDPage page) throws IOException {
                    buffer.getBuffer().setLength(0);
                    super.processPage(page);
                    pages.put(getCurrentPageNo(), normalize(buffer.toString()));
                }
            };
            stripper.setSortByPosition(true);
            stripper.setShouldSeparateByBeads(false);
            stripper.writeText(pdf, buffer);
            return pages;
        } catch (IOException failure) {
            throw unavailable("UNREADABLE_TERMS");
        }
    }

    private String normalize(String text) {
        return WHITESPACE
                .matcher(Normalizer.normalize(text, Normalizer.Form.NFC))
                .replaceAll("");
    }

    private ObjectNode createSchema() {
        var root = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        root.putArray("required").add("verdict").add("reason").add("citations").add("suggestedQuestionText");
        var fields = root.putObject("properties");
        fields.putObject("verdict")
                .put("type", "string")
                .putArray("enum")
                .add("ACCEPT")
                .add("REJECT")
                .add("CONTEXT_INSUFFICIENT");
        var reason = fields.putObject("reason");
        reason.putArray("type").add("string").add("null");
        var reasons = reason.putArray("enum").addNull().add(MISSING_TERMS);
        REJECTION_REASONS.forEach(reasons::add);
        fields.putObject("suggestedQuestionText").putArray("type").add("string").add("null");
        var citation = fields.putObject("citations")
                .put("type", "array")
                .putObject("items")
                .put("type", "object")
                .put("additionalProperties", false);
        citation.putArray("required").add("page").add("quote");
        var citationFields = citation.putObject("properties");
        citationFields.putObject("page").put("type", "integer");
        citationFields.putObject("quote").put("type", "string");
        return root;
    }

    private BusinessException rejected(String reason) {
        return new BusinessException(
                ErrorCode.QUESTION_VALIDATION_FAILED, Map.of("field", "questionText", "reason", reason));
    }

    private BusinessException unavailable(String reason) {
        return new BusinessException(ErrorCode.QUESTION_VALIDATION_CONTEXT_UNAVAILABLE, Map.of("reason", reason));
    }

    private BusinessException invalidResponse() {
        return failed("MODEL_RESPONSE_INVALID");
    }

    private BusinessException failed(String reason) {
        log.warn("Manual question validation failed: reason={}", reason);
        return new BusinessException(
                ErrorCode.AI_CALL_FAILED, Map.of("stage", "MANUAL_QUESTION_VALIDATION", "reason", reason));
    }

    private BusinessException providerFailure(ResponsesClient.Result response) {
        if (response == null) {
            return invalidResponse();
        }
        if (response instanceof ResponsesClient.HttpFailure http) {
            log.warn("Manual question validation failed: upstreamStatus={}", http.statusCode());
            return new BusinessException(
                    ErrorCode.AI_CALL_FAILED,
                    Map.of(
                            "stage",
                            "MANUAL_QUESTION_VALIDATION",
                            "reason",
                            "UPSTREAM_HTTP_ERROR",
                            "upstreamStatus",
                            http.statusCode()));
        }
        String reason = switch (response) {
            case ResponsesClient.Failure failure ->
                failure == ResponsesClient.Failure.TIMEOUT ? "UPSTREAM_TIMEOUT" : "UPSTREAM_" + failure.name();
            case ResponsesClient.Incomplete ignored -> "UPSTREAM_INCOMPLETE";
            case ResponsesClient.Refused ignored -> "UPSTREAM_REFUSED";
            default -> "MODEL_RESPONSE_INVALID";
        };
        return failed(reason);
    }

    private record Citation(int page, String quote) {}
}
