package com.sona.api.document.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sona.api.global.auth.AuthenticatedMockMvcTest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 문서 저장소(S3) 설정이 없는 앱에서 인증된 업로드는 원인 없는 500 이 아니라 503 STORAGE_UNAVAILABLE 로 거절된다 (이슈 #82).
 * test 프로필에는 저장소·등록 빈이 없어 S3 설정이 없는 로컬과 같다.
 */
@SpringBootTest
@ActiveProfiles("test")
class StorageUnavailableHttpTest extends AuthenticatedMockMvcTest {

    @Autowired
    MockMvc mvc;

    @Test
    void 저장소가_없으면_인증된_업로드를_503_STORAGE_UNAVAILABLE로_거절한다() throws Exception {
        byte[] pdf = pdf();
        mvc.perform(withCsrf(multipart("/api/v1/reviews")
                        .part(
                                new MockPart("terms", "terms.pdf", pdf),
                                new MockPart("productGuide", "product-guide.pdf", pdf))
                        .cookie(accessCookie(7L))))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    void 인증_확인은_저장소_확인보다_먼저다() throws Exception {
        mvc.perform(multipart("/api/v1/reviews"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    private static byte[] pdf() throws IOException {
        try (var document = new PDDocument();
                var output = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.save(output);
            return output.toByteArray();
        }
    }
}
