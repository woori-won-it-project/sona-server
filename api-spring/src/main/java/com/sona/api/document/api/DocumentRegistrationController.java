package com.sona.api.document.api;

import com.sona.api.document.application.DocumentPdfParser;
import com.sona.api.document.application.DocumentProductCheck;
import com.sona.api.document.application.DocumentRegistrationService;
import com.sona.api.document.application.DocumentRegistrationService.Registration;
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
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reviews")
@RequiredArgsConstructor
public class DocumentRegistrationController {

    private final ObjectProvider<DocumentPdfParser> pdfParsers;
    private final ObjectProvider<DocumentRegistrationService> registrations;
    private final DocumentProductCheck productCheck;

    @Operation(
            summary = "최초 문서 등록 및 검수 생성 (8)",
            requestBody =
                    @RequestBody(
                            required = true,
                            content =
                                    @Content(
                                            mediaType = MediaType.MULTIPART_FORM_DATA_VALUE,
                                            schema = @Schema(implementation = RegistrationParts.class))))
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Registration> register(
            @Parameter(hidden = true) @LoginMember Long memberId, HttpServletRequest request)
            throws IOException, ServletException {
        var parsed = configured(pdfParsers).parse(request.getParts());
        // 다른 상품의 약관·설명서가 섞이면 저장하기 전에 막는다 (이슈 #126). 검수가 아직 없어 reviewId 는 null
        productCheck.check(null, parsed.terms().source(), parsed.productGuide().source());
        return ApiResponse.of(configured(registrations).register(memberId, parsed.terms(), parsed.productGuide()));
    }

    private static <T> T configured(ObjectProvider<T> provider) {
        T bean = provider.getIfAvailable();
        if (bean == null) {
            // 등록 빈은 문서 저장소(S3 버킷) 설정이 있을 때만 만들어진다
            throw new BusinessException(ErrorCode.STORAGE_UNAVAILABLE);
        }
        return bean;
    }

    private record RegistrationParts(
            @Schema(type = "string", format = "binary", requiredMode = Schema.RequiredMode.REQUIRED)
            String terms,

            @Schema(type = "string", format = "binary", requiredMode = Schema.RequiredMode.REQUIRED)
            String productGuide) {}
}
