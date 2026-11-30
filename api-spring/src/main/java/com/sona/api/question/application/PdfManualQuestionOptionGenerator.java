package com.sona.api.question.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient;
import java.io.IOException;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;

final class PdfManualQuestionOptionGenerator implements ManualQuestionOptionGenerator {
    private static final Logger log = LoggerFactory.getLogger(PdfManualQuestionOptionGenerator.class);
    private static final String SCHEMA_NAME = "manual_question_numeric_options_v2";
    private static final int MAX_PDF_BYTES = 20 * 1024 * 1024;
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:\\.[0-9]+)?");
    private static final Pattern SPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    private final DocumentStorage storage;
    private final ResponsesClient client;
    private final ObjectMapper mapper;
    private final String model;
    private final Duration timeout;
    private final String instructions;
    private final ObjectNode schema;

    PdfManualQuestionOptionGenerator(
            DocumentStorage storage, ResponsesClient client, ObjectMapper mapper, String model, Duration timeout)
            throws IOException {
        this.storage = storage;
        this.client = client;
        this.mapper = mapper;
        this.model = model;
        this.timeout = timeout;
        this.instructions = new String(
                new ClassPathResource("prompts/" + SCHEMA_NAME + ".md")
                        .getInputStream()
                        .readAllBytes(),
                StandardCharsets.UTF_8);
        this.schema = schema();
    }

    @Override
    public GeneratedQuestion generate(String questionText, String termsKey, String productGuideKey) {
        if (productGuideKey == null || productGuideKey.isBlank()) {
            throw failed();
        }
        byte[] termsBytes = readOriginal(termsKey);
        byte[] guideBytes = readOriginal(productGuideKey);
        try (var termsPdf = Loader.loadPDF(termsBytes);
                var guidePdf = Loader.loadPDF(guideBytes)) {
            if (termsPdf.getNumberOfPages() == 0
                    || termsPdf.isEncrypted()
                    || guidePdf.getNumberOfPages() == 0
                    || guidePdf.isEncrypted()) {
                throw failed();
            }
            var input = mapper.createObjectNode().put("questionText", questionText);
            var result = client.respond(new ResponsesClient.Request(
                    model,
                    instructions,
                    List.of(
                            new ResponsesClient.Text(input.toString()),
                            new ResponsesClient.Pdf("terms.pdf", termsBytes),
                            new ResponsesClient.Pdf("product-guide.pdf", guideBytes)),
                    SCHEMA_NAME,
                    schema,
                    timeout));
            if (!(result instanceof ResponsesClient.Completed completed)) {
                if (result == ResponsesClient.Failure.TIMEOUT) {
                    throw new BusinessException(
                            ErrorCode.AI_CALL_FAILED,
                            java.util.Map.of("stage", "MANUAL_QUESTION_OPTIONS", "reason", "UPSTREAM_TIMEOUT"));
                }
                if (result instanceof ResponsesClient.HttpFailure http) {
                    log.warn("Manual option generation failed: upstreamStatus={}", http.statusCode());
                    throw new BusinessException(
                            ErrorCode.AI_CALL_FAILED,
                            Map.of(
                                    "stage",
                                    "MANUAL_QUESTION_OPTIONS",
                                    "reason",
                                    "UPSTREAM_HTTP_ERROR",
                                    "upstreamStatus",
                                    http.statusCode()));
                }
                throw failed("UPSTREAM_OPTION_RESPONSE_INVALID");
            }
            return parse(completed.json(), termsPdf, guidePdf);
        } catch (IOException failure) {
            throw failed();
        }
    }

    private byte[] readOriginal(String termsKey) {
        try (var stream = storage.get(termsKey).orElseThrow(PdfManualQuestionOptionGenerator::failed)) {
            var bytes = stream.readNBytes(MAX_PDF_BYTES + 1);
            if (bytes.length == 0 || bytes.length > MAX_PDF_BYTES) {
                throw failed();
            }
            return bytes;
        } catch (IOException failure) {
            throw failed();
        }
    }

    private GeneratedQuestion parse(String payload, PDDocument termsPdf, PDDocument guidePdf) {
        JsonNode root;
        try {
            root = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(payload == null ? "" : payload);
        } catch (IOException failure) {
            throw failed();
        }
        if (!root.isObject()
                || root.size() != 3
                || !root.path("options").isArray()
                || root.path("options").size() != 3
                || !root.path("keyPhrases").isArray()) {
            throw failed("INVALID_OPTION_RESPONSE");
        }
        var evidence = root.path("answerEvidence");
        int reportedPage = evidence.path("page").asInt(-1);
        String evidenceQuote = evidence.path("quote").asText("");
        String compactQuote = normalize(evidenceQuote);
        DocumentType document = switch (evidence.path("document").asText()) {
            case "TERMS" -> DocumentType.TERMS;
            case "PRODUCT_GUIDE" -> DocumentType.PRODUCT_GUIDE;
            default -> throw failed("INVALID_ANSWER_EVIDENCE");
        };
        if (!evidence.isObject()
                || evidence.size() != 3
                || !evidence.path("page").isIntegralNumber()
                || !evidence.path("page").canConvertToInt()
                || reportedPage < 1
                || !evidence.path("quote").isTextual()
                || compactQuote.length() < 12
                || evidenceQuote.length() > 500) {
            throw failed("INVALID_ANSWER_EVIDENCE");
        }
        var sourcePdf = document == DocumentType.TERMS ? termsPdf : guidePdf;
        int evidencePage = locatePage(sourcePdf, reportedPage, compactQuote);
        var values = new HashSet<String>();
        var options = new ArrayList<GeneratedOption>();
        int correctCount = 0;
        for (var row : root.path("options")) {
            if (!row.isObject()
                    || row.size() != 3
                    || !row.path("value").isTextual()
                    || !row.path("correct").isBoolean()
                    || !row.path("critical").isBoolean()) {
                throw failed();
            }
            String value = row.path("value").textValue().strip();
            boolean correct = row.path("correct").booleanValue();
            boolean critical = row.path("critical").booleanValue();
            if (value.length() > 16 || !NUMBER.matcher(value).matches() || (correct && critical)) {
                throw failed("INVALID_NUMERIC_OPTIONS");
            }
            String number = new BigDecimal(value).stripTrailingZeros().toPlainString();
            if (!values.add(number)) {
                throw failed("INVALID_NUMERIC_OPTIONS");
            }
            if (correct) {
                correctCount++;
            }
            options.add(new GeneratedOption(number, correct, critical));
        }
        if (correctCount != 1) {
            throw failed("INVALID_NUMERIC_OPTIONS");
        }
        var phrases = new LinkedHashSet<String>();
        if (!root.path("keyPhrases").isEmpty()) {
            var guidePages = extractPages(guidePdf);
            for (var phrase : root.path("keyPhrases")) {
                String value = phrase.asText("").strip();
                if (phrase.isTextual()
                        && value.length() >= 3
                        && value.length() <= 255
                        && guidePages.values().stream().anyMatch(page -> page.contains(normalize(value)))) {
                    phrases.add(value);
                }
                if (phrases.size() == 5) {
                    break;
                }
            }
        }
        return new GeneratedQuestion(options, document, evidencePage, evidenceQuote, List.copyOf(phrases));
    }

    private int locatePage(PDDocument document, int reportedPage, String quote) {
        if (reportedPage <= document.getNumberOfPages()
                && extractPage(document, reportedPage).contains(quote)) {
            return reportedPage;
        }
        var matches = extractPages(document).entrySet().stream()
                .filter(page -> page.getValue().contains(quote))
                .map(Map.Entry::getKey)
                .limit(2)
                .toList();
        if (matches.size() != 1) {
            throw failed("ANSWER_EVIDENCE_UNVERIFIED");
        }
        return matches.getFirst();
    }

    private Map<Integer, String> extractPages(PDDocument pdf) {
        Map<Integer, String> pages = new LinkedHashMap<>();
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
            throw failed("ANSWER_DOCUMENT_UNREADABLE");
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
            throw failed();
        }
    }

    private String normalize(String text) {
        return SPACE.matcher(Normalizer.normalize(text, Normalizer.Form.NFC))
                .replaceAll("")
                .strip();
    }

    private ObjectNode schema() {
        var properties = mapper.createObjectNode();
        var option = mapper.createObjectNode();
        var fields = mapper.createObjectNode();
        fields.set("value", mapper.createObjectNode().put("type", "string"));
        fields.set("correct", mapper.createObjectNode().put("type", "boolean"));
        fields.set("critical", mapper.createObjectNode().put("type", "boolean"));
        option.put("type", "object").put("additionalProperties", false).set("properties", fields);
        option.putArray("required").add("value").add("correct").add("critical");
        properties.set("options", mapper.createObjectNode().put("type", "array").set("items", option));
        var evidenceFields = mapper.createObjectNode();
        var evidenceDocument = mapper.createObjectNode().put("type", "string");
        evidenceDocument.putArray("enum").add("TERMS").add("PRODUCT_GUIDE");
        evidenceFields.set("document", evidenceDocument);
        evidenceFields.set("page", mapper.createObjectNode().put("type", "integer"));
        evidenceFields.set("quote", mapper.createObjectNode().put("type", "string"));
        var evidence = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        evidence.set("properties", evidenceFields);
        evidence.putArray("required").add("document").add("page").add("quote");
        properties.set("answerEvidence", evidence);
        properties.set(
                "keyPhrases",
                mapper.createObjectNode()
                        .put("type", "array")
                        .set("items", mapper.createObjectNode().put("type", "string")));
        var root = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        root.set("properties", properties);
        root.putArray("required").add("options").add("answerEvidence").add("keyPhrases");
        return root;
    }

    private static BusinessException failed() {
        return failed("OPTION_GENERATION_FAILED");
    }

    private static BusinessException failed(String reason) {
        log.warn("Manual option generation failed: reason={}", reason);
        return new BusinessException(
                ErrorCode.AI_CALL_FAILED, Map.of("stage", "MANUAL_QUESTION_OPTIONS", "reason", reason));
    }
}
