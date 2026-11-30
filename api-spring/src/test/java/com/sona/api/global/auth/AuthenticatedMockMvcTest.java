package com.sona.api.global.auth;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.sona.api.global.auth.JwtTokenService.VerifiedToken;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
public abstract class AuthenticatedMockMvcTest {

    @Autowired
    private AuthSessionService sessions;

    @Autowired
    private CsrfTokenService csrfTokens;

    @MockitoBean(enforceOverride = true)
    private RedisAuthSessionStore redis;

    @BeforeEach
    void isolateRedisSessions() {
        Map<UUID, Long> membersBySession = new ConcurrentHashMap<>();
        when(redis.create(any())).thenAnswer(invocation -> {
            VerifiedToken refresh = invocation.getArgument(0);
            return membersBySession.putIfAbsent(refresh.sessionId(), refresh.memberId()) == null;
        });
        when(redis.isAccessActive(any())).thenAnswer(invocation -> {
            VerifiedToken access = invocation.getArgument(0);
            return Long.valueOf(access.memberId()).equals(membersBySession.get(access.sessionId()));
        });
    }

    protected Cookie accessCookie(long memberId) {
        return new Cookie(AuthCookies.ACCESS, sessions.login(memberId).access().value());
    }

    protected MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder request) {
        String csrf = csrfTokens.issue();
        return request.cookie(new Cookie(AuthCookies.CSRF, csrf)).header(CsrfTokenService.HEADER, csrf);
    }
}
