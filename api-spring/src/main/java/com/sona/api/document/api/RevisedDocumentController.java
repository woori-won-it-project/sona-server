package com.sona.api.document.api;

import com.sona.api.document.application.DocumentPdfParser;
import com.sona.api.document.application.DocumentRegistrationService.PdfUpload;
import com.sona.api.document.application.RevisedDocumentService;
import com.sona.api.document.application.RevisedDocumentService.RevisedDocument;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.auth.LoginMember;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 10 수정본 등록 (이슈 #90). 프론트 {@code revisedDocument.js} 의 요청 형식을 따른다 */
@RestController
@RequestMapping("/api/v1/reviews")
@RequiredArgsConstructor
public class RevisedDocumentController {

    private final DocumentPdfParser parser = new DocumentPdfParser();
    private final RevisedDocumentService revisedDocuments;

    @Operation(
            summary = "수정본 등록 (10)",
            description = "첫 실험이 끝난 검수에 고친 상품설명서 PDF 하나를 다음 버전으로 올린다. 상품설명서만 받는다. "
                    + "페르소나가 읽을 글은 재실험을 시작할 때 이전 버전과 같은 쪽으로 만든다",
            requestBody =
                    @RequestBody(
                            required = true,
                            content =
                                    @Content(
                                            mediaType = MediaType.MULTIPART_FORM_DATA_VALUE,
                                            schema = @Schema(implementation = RevisedParts.class))))
    @PostMapping(value = "/{reviewId}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<RevisedDocument> register(
            @Parameter(hidden = true) @LoginMember Long memberId,
            @PathVariable Long reviewId,
            @Parameter(hidden = true) @RequestParam("documentType") String documentType,
            @Parameter(hidden = true) @RequestParam(value = "parentExperimentId", required = false)
                    Long parentExperimentId,
            HttpServletRequest request)
            throws IOException, ServletException {
        if (!DocumentType.PRODUCT_GUIDE.name().equals(documentType)) {
            throw new BusinessException(ErrorCode.ONLY_PRODUCT_GUIDE_ALLOWED);
        }
        PdfUpload checked = parser.parseRevised(request.getParts());
        byte[] bytes;
        try (var input = checked.source().open()) {
            bytes = input.readAllBytes();
        }
        var pdf = new PdfUpload(checked.filename(), bytes.length, () -> new ByteArrayInputStream(bytes));
        return ApiResponse.of(revisedDocuments.register(memberId, reviewId, parentExperimentId, pdf, bytes));
    }

    private record RevisedParts(
            @Schema(example = "PRODUCT_GUIDE", requiredMode = Schema.RequiredMode.REQUIRED)
            String documentType,

            @Schema(description = "재실험 기준 실험 ID. 주면 문서를 저장하기 전에 기준이 될 수 있는지 먼저 검사한다", example = "92")
            Long parentExperimentId,

            @Schema(type = "string", format = "binary", requiredMode = Schema.RequiredMode.REQUIRED)
            String files) {}
}
