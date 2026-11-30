package com.sona.api.document.api;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sona.api.document.application.DocumentPdfParser;
import com.sona.api.document.application.DocumentRegistrationService;
import com.sona.api.document.application.DocumentRegistrationService.Registration;
import com.sona.api.global.auth.AuthenticatedMockMvcTest;
import com.sona.api.review.domain.ReviewStatus;
import com.sona.api.review.domain.ReviewStep;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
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
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@ActiveProfiles("test")
@Import(DocumentRegistrationHttpTest.ParserConfiguration.class)
class DocumentRegistrationHttpTest extends AuthenticatedMockMvcTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    DocumentRegistrationService registration;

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
