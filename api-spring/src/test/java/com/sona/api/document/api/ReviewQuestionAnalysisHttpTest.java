package com.sona.api.document.api;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sona.api.document.application.analysis.ReviewQuestionAnalysis;
import com.sona.api.global.auth.AuthenticatedMockMvcTest;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
        properties = {
            "spring.datasource.url=jdbc:h2:mem:sona-analysis-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=false",
            "spring.sql.init.mode=always",
            "spring.sql.init.schema-locations=classpath:mock/schema.sql"
        })
@ActiveProfiles("test")
class ReviewQuestionAnalysisHttpTest extends AuthenticatedMockMvcTest {
    private static final String ANALYSIS = "/api/v1/reviews/{reviewId}/analysis";

    @Autowired
    MockMvc mvc;

    @MockitoBean
    ReviewQuestionAnalysis analysis;

    @Test
    void returnsOnlyTheAcceptedReviewState() throws Exception {
        mvc.perform(withCsrf(post(ANALYSIS, 15L).cookie(accessCookie(7L))))
                .andExpect(status().isAccepted())
                .andExpect(content().json("""
                                {"data":{"reviewId":15,"currentStep":"ANALYZING"}}
                                """, JsonCompareMode.STRICT));

        verify(analysis).submit(7L, 15L);
    }

    @Test
    void returnsTheAnalysisErrorWhenAnalysisIsUnavailable() throws Exception {
        doThrow(new BusinessException(ErrorCode.AI_CALL_FAILED)).when(analysis).submit(7L, 15L);

        mvc.perform(withCsrf(post(ANALYSIS, 15L).cookie(accessCookie(7L))))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("AI_CALL_FAILED"));
    }
}
