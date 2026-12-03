package com.sona.api.document.api;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sona.api.document.application.DocumentPdfParser;
import com.sona.api.document.application.DocumentProductCheck;
import com.sona.api.document.application.DocumentRegistrationService;
import com.sona.api.document.application.DocumentRegistrationService.Registration;
import com.sona.api.global.auth.AuthenticatedMockMvcTest;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@ActiveProfiles("test")
@Import(DocumentRegistrationHttpTest.ParserConfiguration.class)
class DocumentRegistrationHttpTest extends AuthenticatedMockMvcTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    DocumentRegistrationService registration;

    @MockitoSpyBean
    DocumentProductCheck productCheck;

    @Test
    void declaresBothRequiredPdfPartsInOpenApi() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/v1/reviews'].post.requestBody.required")
                        .value(true))
                .andExpect(jsonPath("$.components.schemas.RegistrationParts.required")
                        .value(containsInAnyOrder("terms", "productGuide")));
    }

    @Test
    void registersTwoPdfsForTheAuthenticatedMember() throws Exception {
        when(registration.register(eq(7L), any(), any()))
                .thenReturn(new Registration(
                        15L, "product-guide.pdf", ReviewStatus.IN_PROGRESS, ReviewStep.DOC_UPLOAD, List.of()));
        byte[] pdf = pdf();

        mvc.perform(withCsrf(multipart("/api/v1/reviews")
                        .part(
                                new MockPart("terms", "terms.pdf", pdf),
                                new MockPart("productGuide", "product-guide.pdf", pdf))
                        .cookie(accessCookie(7L))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.reviewId").value(15))
                .andExpect(jsonPath("$.data.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.data.currentStep").value("DOC_UPLOAD"));
    }

    @Test
    void rejectsDifferentProductsWithProductNamesBeforeRegistration() throws Exception {
        String message = "보험약관과 상품설명서가 같은 상품인지 확인해 주세요. 약관: 무배당엔젤 New독특한암치료보험(갱신형) / 설명서: 무배당우리WON하는암보험";
        doThrow(new BusinessException(
                        ErrorCode.DOCUMENT_PRODUCT_MISMATCH,
                        message,
                        Map.of(
                                "termsProductName", "무배당엔젤 New독특한암치료보험(갱신형)",
                                "guideProductName", "무배당우리WON하는암보험")))
                .when(productCheck)
                .check(isNull(), any(), any());

        mvc.perform(withCsrf(multipart("/api/v1/reviews")
                        .part(
                                new MockPart("terms", "terms.pdf", pdf()),
                                new MockPart("productGuide", "product-guide.pdf", pdf()))
                        .cookie(accessCookie(7L))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("DOCUMENT_PRODUCT_MISMATCH"))
                .andExpect(jsonPath("$.message").value(message))
                .andExpect(jsonPath("$.details.guideProductName").value("무배당우리WON하는암보험"));
        verifyNoInteractions(registration);
    }

    @Test
    void rejectsUnauthenticatedAndIncompleteRequestsBeforeRegistration() throws Exception {
        mvc.perform(multipart("/api/v1/reviews"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(withCsrf(multipart("/api/v1/reviews")
                        .part(new MockPart("terms", "terms.pdf", pdf()))
                        .cookie(accessCookie(7L))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUIRED_DOCUMENT_MISSING"));
        verifyNoInteractions(registration);
    }

    @Test
    void rejectsAuthenticatedUploadWithoutCsrfBeforeRegistration() throws Exception {
        mvc.perform(multipart("/api/v1/reviews").cookie(accessCookie(7L)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_CSRF_TOKEN"));
        verifyNoInteractions(registration);
    }

    private static byte[] pdf() throws IOException {
        try (var document = new PDDocument();
                var output = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.save(output);
            return output.toByteArray();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ParserConfiguration {
        @Bean
        DocumentPdfParser parser() {
            return new DocumentPdfParser();
        }
    }
}
