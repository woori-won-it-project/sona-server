package com.sona.api.document.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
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

@SpringBootTest
@ActiveProfiles("test")
class ReviewQuestionAnalysisHttpTest extends AuthenticatedMockMvcTest {
    private static final String ANALYSIS = "/api/v1/reviews/{reviewId}/analysis";

    @Autowired
    MockMvc mvc;

    @MockitoBean
    ReviewQuestionAnalysis analysis;

    @Test
    void returnsOnlyTheReviewStateAfterAnalysisCompletes() throws Exception {
        mvc.perform(withCsrf(post(ANALYSIS, 15L).cookie(accessCookie(7L))))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                                {"data":{"reviewId":15,"status":"IN_PROGRESS","currentStep":"QUESTION_SELECT"}}
                                """, JsonCompareMode.STRICT));

        verify(analysis).analyze(7L, 15L);
    }

    @Test
    void returnsTheAnalysisErrorWhenAnalysisFails() throws Exception {
        when(analysis.analyze(7L, 15L)).thenThrow(new BusinessException(ErrorCode.AI_CALL_FAILED));

        mvc.perform(withCsrf(post(ANALYSIS, 15L).cookie(accessCookie(7L))))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("AI_CALL_FAILED"));
    }
}
