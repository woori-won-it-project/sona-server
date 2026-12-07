package com.sona.api.global.auth;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sona.api.global.error.*;
import jakarta.servlet.http.Cookie;
import java.time.*;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AuthSessionUnitTest {
    private final JwtTokenService tokens = mock(JwtTokenService.class);
    private final RedisAuthSessionStore store = mock(RedisAuthSessionStore.class);
    private final AuthSessionService sessions = new AuthSessionService(tokens, store);
    private final JwtTokenService.VerifiedToken access = mock(JwtTokenService.VerifiedToken.class);
    private final JwtTokenService.VerifiedToken refresh = mock(JwtTokenService.VerifiedToken.class);
    private final JwtTokenService.TokenPair pair = new JwtTokenService.TokenPair(
            new JwtTokenService.IssuedToken("access", access), new JwtTokenService.IssuedToken("refresh", refresh));

    @Test
    void issuesAndRotatesOnlyWhenStoreAcceptsTheTransition() {
        var request = request();
        when(tokens.issue(7)).thenReturn(pair);
        when(store.create(refresh)).thenReturn(true, false);
        when(tokens.verifyRefresh("old-refresh")).thenReturn(Optional.of(refresh));
        when(tokens.prepareRotation(refresh)).thenReturn(Optional.of(pair));
        when(store.rotate(refresh, refresh)).thenReturn(true, false);

        assertThat(sessions.login(7)).isSameAs(pair);
        assertCode(() -> sessions.login(7), ErrorCode.INTERNAL_ERROR);
        assertThat(sessions.refresh(request)).isSameAs(pair);
        assertCode(() -> sessions.refresh(request), ErrorCode.UNAUTHORIZED);
    }

    @Test
    void authenticatesOnlyActiveSessionAndReportsStoreFailures() {
        var request = request();
        when(tokens.verifyAccess("old-access")).thenReturn(Optional.of(access));
        when(access.memberId()).thenReturn(7L);
        when(store.isAccessActive(access))
                .thenReturn(true, false)
                .thenThrow(new DataAccessResourceFailureException("unavailable"));

        assertThat(sessions.requireMember(request)).isEqualTo(7);
        assertCode(() -> sessions.requireMember(request), ErrorCode.UNAUTHORIZED);
        assertCode(() -> sessions.requireMember(request), ErrorCode.INTERNAL_ERROR);
        request.setCookies(new Cookie(AuthCookies.ACCESS, "old-access"), new Cookie(AuthCookies.ACCESS, "duplicate"));
        assertCode(() -> sessions.requireMember(request), ErrorCode.UNAUTHORIZED);
        verify(tokens).verifyAccess(null);
    }

    @Test
    void logoutFallsBackOnlyForMatchingSessionOrMissingAccess() {
        var request = request();
        when(tokens.verifyAccess("old-access")).thenReturn(Optional.of(access), Optional.of(access), Optional.empty());
        when(tokens.verifyRefresh("old-refresh")).thenReturn(Optional.of(refresh));
        when(access.memberId()).thenReturn(7L);
        when(refresh.memberId()).thenReturn(8L);
        when(store.revokeByAccess(access)).thenReturn(true, false);

        sessions.logout(request);
        verify(tokens, never()).verifyRefresh("old-refresh");
        sessions.logout(request);
        verify(store, never()).revokeByRefresh(refresh);
        sessions.logout(request);
        verify(store).revokeByRefresh(refresh);
    }

    @Test
    void cookiePathsSecurityFlagsAndExpirationFollowTokenPurpose() {
        var now = Instant.parse("2026-02-03T10:00:00Z");
        when(access.expiresAt()).thenReturn(now.plusSeconds(45));
        when(refresh.expiresAt()).thenReturn(now.minusSeconds(1));
        var cookies = new AuthCookies(Clock.fixed(now, ZoneOffset.UTC), true);
        var response = new MockHttpServletResponse();
        cookies.writeTokens(response, pair);
        cookies.writeCsrf(response, "csrf");

        assertThat(response.getHeaders("Set-Cookie"))
                .satisfiesExactly(
                        value -> assertThat(value)
                                .startsWith("accessToken=access;")
                                .contains("Path=/api/v1;", "Max-Age=45", "HttpOnly", "Secure", "SameSite=Strict"),
                        value -> assertThat(value)
                                .startsWith("refreshToken=refresh;")
                                .contains("Path=/api/v1/auth;", "Max-Age=0", "HttpOnly"),
                        value -> assertThat(value)
                                .startsWith("XSRF-TOKEN=csrf;")
                                .contains("Path=/;", "Secure")
                                .doesNotContain("HttpOnly", "Max-Age"));
        var cleared = new MockHttpServletResponse();
        cookies.clear(cleared);
        assertThat(cleared.getHeaders("Set-Cookie"))
                .hasSize(3)
                .allSatisfy(value -> assertThat(value).contains("=;", "Max-Age=0"));
    }

    @Test
    void csrfRequiresMatchingSignedCookieAndSingleHeader() {
        var csrf = new CsrfTokenService(new byte[32]);
        String token = csrf.issue();
        assertThat(csrf.issue()).isNotEqualTo(token);
        csrf.verify(csrfRequest(token, token));

        for (var request : java.util.List.of(
                csrfRequest(token, csrf.issue()),
                csrfRequest("short", "short"),
                csrfRequest(token.replace('.', '_'), token.replace('.', '_')),
                csrfRequest("!".repeat(43) + token.substring(43), "!".repeat(43) + token.substring(43)),
                new MockHttpServletRequest())) {
            assertCode(() -> csrf.verify(request), ErrorCode.INVALID_CSRF_TOKEN);
        }
        var duplicate = csrfRequest(token, token);
        duplicate.addHeader(CsrfTokenService.HEADER, token);
        assertCode(() -> csrf.verify(duplicate), ErrorCode.INVALID_CSRF_TOKEN);
    }

    private static MockHttpServletRequest request() {
        var request = new MockHttpServletRequest();
        request.setCookies(
                new Cookie(AuthCookies.ACCESS, "old-access"), new Cookie(AuthCookies.REFRESH, "old-refresh"));
        return request;
    }

    private static MockHttpServletRequest csrfRequest(String header, String cookie) {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie(AuthCookies.CSRF, cookie));
        request.addHeader(CsrfTokenService.HEADER, header);
        return request;
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
    }
}
