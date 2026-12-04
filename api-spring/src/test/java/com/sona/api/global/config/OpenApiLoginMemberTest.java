package com.sona.api.global.config;

import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** 로그인 회원 ID(@LoginMember)는 쿠키에서 서버가 채운다. Swagger 에 요청 파라미터로 보이면 안 된다 (이슈 #98) */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenApiLoginMemberTest {

    @Autowired
    MockMvc mvc;

    @Test
    void 어떤_API에도_memberId_파라미터가_보이지_않는다() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                // 실험·페르소나·수정 제안 API 가 문서에 실제로 있는지 먼저 확인한다
                .andExpect(jsonPath("$.paths['/api/v1/experiments/{experimentId}']")
                        .exists())
                .andExpect(jsonPath("$.paths['/api/v1/reviews/{reviewId}/personas']")
                        .exists())
                .andExpect(jsonPath("$.paths['/api/v1/experiments/{experimentId}/revisions']")
                        .exists())
                .andExpect(jsonPath("$.paths..parameters[*].name", not(empty())))
                .andExpect(
                        jsonPath("$.paths..parameters[?(@.name == 'memberId')]").isEmpty());
    }

    @Test
    void 현재_회원_조회는_쿠키_인증을_사용하고_요청_파라미터가_없다() throws Exception {
        String operation = "$.paths['/api/v1/auth/me'].get";
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.security[0].cookieAuth").isArray())
                .andExpect(jsonPath(operation + ".parameters").doesNotExist())
                .andExpect(jsonPath(operation + ".requestBody").doesNotExist())
                .andExpect(jsonPath(operation + ".responses['200'].content.*.schema")
                        .isNotEmpty())
                .andExpect(jsonPath(operation + ".responses['401'].description").value("UNAUTHORIZED"));
    }
}
