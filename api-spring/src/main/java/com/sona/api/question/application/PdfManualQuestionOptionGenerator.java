package com.sona.api.question.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentUploadValidator;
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
    private static final String SCHEMA_NAME = "manual_question_numeric_options_v3";
    /** 업로드 한도와 같다. GPT 에는 PDF 가 아니라 고른 쪽의 글만 보내므로 파일 크기로 더 막지 않는다 (이슈 #228) */
    static final int MAX_PDF_BYTES = DocumentUploadValidator.MAX_FILE_SIZE;
    /** 문서 하나에서 GPT 에 보낼 글자 상한 기본값. 넘으면 질문과 관련된 쪽만 고른다 (이슈 #228) */
    static final int DEFAULT_MAX_SOURCE_CHARS = 60_000;

    private static final int MAX_PASSAGE_CHARS = 450;
    private static final int PASSAGE_OVERLAP = 120;
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:\\.[0-9]+)?");
    private static final Pattern SPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    private final DocumentStorage storage;
    private final ResponsesClient client;
    private final ObjectMapper mapper;
    private final String model;
    private final Duration timeout;
    private final String instructions;
    private final ObjectNode schema;
    private final int maxSourceChars;

    PdfManualQuestionOptionGenerator(
            DocumentStorage storage, ResponsesClient client, ObjectMapper mapper, String model, Duration timeout)
            throws IOException {
        this(storage, client, mapper, model, timeout, DEFAULT_MAX_SOURCE_CHARS);
    }

    PdfManualQuestionOptionGenerator(
            DocumentStorage storage,
            ResponsesClient client,
            ObjectMapper mapper,
            String model,
            Duration timeout,
            int maxSourceChars)
            throws IOException {
        this.maxSourceChars = maxSourceChars;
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
            var passages = new LinkedHashMap<String, SourcePassage>();
            collectPassages(termsPdf, questionText, DocumentType.TERMS, "T", passages);
            collectPassages(guidePdf, questionText, DocumentType.PRODUCT_GUIDE, "G", passages);
            if (passages.isEmpty()) {
                throw failed("ANSWER_DOCUMENT_UNREADABLE");
            }

            var input = mapper.createObjectNode().put("questionText", questionText);
            var sources = input.putArray("sourcePassages");
            passages.forEach((id, passage) -> sources.addObject()
                    .put("id", id)
                    .put("document", passage.document().name())
                    .put("text", passage.text()));
            var result = client.respond(new ResponsesClient.Request(
                    model,
                    instructions,
                    List.of(new ResponsesClient.Text(input.toString())),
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
            return parse(completed.json(), passages);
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

    private GeneratedQuestion parse(String payload, Map<String, SourcePassage> passages) {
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
                || !root.has("answerEvidenceId")
                || !root.path("keyPhrases").isArray()) {
            throw failed("INVALID_OPTION_RESPONSE");
        }
        var evidenceId = root.path("answerEvidenceId");
        if (evidenceId.isNull() && root.path("options").isEmpty()) {
            throw failed("ANSWER_EVIDENCE_NOT_FOUND");
        }
        var evidence = passages.get(evidenceId.textValue());
        if (evidence == null) {
            throw failed("ANSWER_EVIDENCE_UNVERIFIED");
        }
        if (root.path("options").size() != 3) {
            throw failed("INVALID_OPTION_RESPONSE");
        }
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
            var guidePassages = passages.values().stream()
                    .filter(passage -> passage.document() == DocumentType.PRODUCT_GUIDE)
                    .map(passage -> normalize(passage.text()))
                    .toList();
            for (var phrase : root.path("keyPhrases")) {
                String value = phrase.asText("").strip();
                if (phrase.isTextual()
                        && value.length() >= 3
                        && value.length() <= 255
                        && guidePassages.stream().anyMatch(page -> page.contains(normalize(value)))) {
                    phrases.add(value);
                }
                if (phrases.size() == 5) {
                    break;
                }
            }
        }
        return new GeneratedQuestion(
                options, evidence.document(), evidence.page(), evidence.text(), List.copyOf(phrases));
    }

    private void collectPassages(
            PDDocument pdf,
            String questionText,
            DocumentType documentType,
            String prefix,
            Map<String, SourcePassage> passages)
            throws IOException {
        var pages = pageTexts(pdf);
        var selected = SourcePageSelector.select(questionText, pages, maxSourceChars);
        if (selected.size() < pages.size()) {
            log.info(
                    "Manual option sources narrowed: document={} pages={} selected={} chars={}",
                    documentType,
                    pages.size(),
                    selected.size(),
                    selected.stream()
                            .mapToInt(page -> pages.get(page - 1).length())
                            .sum());
        }
        for (int page : selected) {
            addPassages(pages.get(page - 1), documentType, prefix, page, passages);
        }
    }

    /** 쪽별 글 (0번이 1쪽) */
    private static List<String> pageTexts(PDDocument pdf) throws IOException {
        var pages = new ArrayList<String>();
        var buffer = new StringWriter();
        var stripper = new PDFTextStripper() {
            @Override
            public void processPage(PDPage page) throws IOException {
                buffer.getBuffer().setLength(0);
                super.processPage(page);
                pages.add(buffer.toString());
            }
        };
        stripper.setSortByPosition(true);
        stripper.setShouldSeparateByBeads(false);
        stripper.writeText(pdf, buffer);
        return pages;
    }

    private void addPassages(
            String text, DocumentType document, String prefix, int page, Map<String, SourcePassage> passages) {
        int sequence = 0;
        for (int start = 0; start < text.length(); ) {
            int end = Math.min(start + MAX_PASSAGE_CHARS, text.length());
            if (end < text.length()) {
                // Keep nearby lines together where possible and overlap at a word boundary.
                int boundary = end;
                while (boundary > end - PASSAGE_OVERLAP && !Character.isWhitespace(text.charAt(boundary - 1))) {
                    boundary--;
                }
                if (boundary > end - PASSAGE_OVERLAP) {
                    end = boundary;
                } else if (Character.isHighSurrogate(text.charAt(end - 1))) {
                    end--;
                }
            }
            String excerpt = text.substring(start, end).strip();
            if (!excerpt.isEmpty()) {
                passages.put(prefix + page + "-" + ++sequence, new SourcePassage(document, page, excerpt));
            }
            if (end == text.length()) {
                break;
            }
            start = end - PASSAGE_OVERLAP;
            while (start < end && !Character.isWhitespace(text.charAt(start - 1))) {
                start++;
            }
            if (start == end) {
                // Even a long token without spaces needs overlap.
                start = end - PASSAGE_OVERLAP;
                if (Character.isLowSurrogate(text.charAt(start))) {
                    start--;
                }
            }
        }
    }

    private record SourcePassage(DocumentType document, int page, String text) {}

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
        var evidenceId = mapper.createObjectNode();
        evidenceId.putArray("type").add("string").add("null");
        properties.set("answerEvidenceId", evidenceId);
        properties.set(
                "keyPhrases",
                mapper.createObjectNode()
                        .put("type", "array")
                        .set("items", mapper.createObjectNode().put("type", "string")));
        var root = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        root.set("properties", properties);
        root.putArray("required").add("options").add("answerEvidenceId").add("keyPhrases");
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
