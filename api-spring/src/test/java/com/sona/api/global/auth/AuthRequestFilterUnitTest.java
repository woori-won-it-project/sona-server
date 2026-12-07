package com.sona.api.global.auth;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import jakarta.servlet.FilterChain;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

class AuthRequestFilterUnitTest {
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final CsrfTokenService csrf = mock(CsrfTokenService.class);
    private final RequestMappingHandlerMapping mappings = mock(RequestMappingHandlerMapping.class);
    private final HandlerExceptionResolver errors = mock(HandlerExceptionResolver.class);
    private final AuthRequestFilter filter =
            new AuthRequestFilter(sessions, csrf, provider(mappings), provider(errors));

    @Test
    void authenticatedMutationExposesMemberToHandlerAndClearsLoggingContext() throws Exception {
        mapped(RequestMethod.PATCH);
        var request = new MockHttpServletRequest("PATCH", "/api/v1/reviews/12");
        var response = new MockHttpServletResponse();
        when(sessions.requireMember(request)).thenReturn(7L);
        var chain = mock(FilterChain.class);
        doAnswer(call -> {
                    assertThat(request.getAttribute(AuthRequestFilter.MEMBER_ID))
                            .isEqualTo(7L);
                    assertThat(MDC.get(AuthRequestFilter.MDC_MEMBER_ID)).isEqualTo("7");
                    throw new IllegalStateException("handler failed");
                })
                .when(chain)
                .doFilter(request, response);

        assertThatThrownBy(() -> filter.doFilter(request, response, chain)).hasMessage("handler failed");

        var order = inOrder(sessions, csrf, chain);
        order.verify(sessions).requireMember(request);
        order.verify(csrf).verify(request);
        order.verify(chain).doFilter(request, response);
        assertThat(MDC.get(AuthRequestFilter.MDC_MEMBER_ID)).isNull();
    }

    @Test
    void headMatchesGetWhileUnmappedMethodsAndPreflightSkipAuthentication() throws Exception {
        mapped(RequestMethod.GET);
        var head = new MockHttpServletRequest("HEAD", "/api/v1/reviews/12");
        when(sessions.requireMember(head)).thenReturn(7L);
        var chain = mock(FilterChain.class);
        var response = new MockHttpServletResponse();
        var post = new MockHttpServletRequest("POST", "/api/v1/reviews/12");
        var options = new MockHttpServletRequest("OPTIONS", "/api/v1/reviews/12");
        var health = new MockHttpServletRequest("GET", "/api/health");

        filter.doFilter(head, response, chain);
        filter.doFilter(post, response, chain);
        filter.doFilter(options, response, chain);
        filter.doFilter(health, response, chain);

        assertThat(head.getAttribute(AuthRequestFilter.MEMBER_ID)).isEqualTo(7L);
        assertThat(post.getAttribute(AuthRequestFilter.MEMBER_ID)).isNull();
        verify(sessions).requireMember(head);
        verifyNoMoreInteractions(sessions);
        verifyNoInteractions(csrf);
        verify(chain).doFilter(post, response);
        verify(chain).doFilter(options, response);
        verify(chain).doFilter(health, response);
    }

    @Test
    void csrfEndpointIsPublicButLoginMutationRequiresCsrfAndStopsOnFailure() throws Exception {
        var issue = new MockHttpServletRequest("GET", "/api/v1/auth/csrf");
        var issueResponse = new MockHttpServletResponse();
        var login = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        var loginResponse = new MockHttpServletResponse();
        var chain = mock(FilterChain.class);
        var failure = new BusinessException(ErrorCode.INVALID_CSRF_TOKEN);
        doThrow(failure).when(csrf).verify(login);
        when(errors.resolveException(login, loginResponse, null, failure)).thenReturn(new ModelAndView());

        filter.doFilter(issue, issueResponse, chain);
        filter.doFilter(login, loginResponse, chain);

        assertThat(issueResponse.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(loginResponse.getHeader("Cache-Control")).isEqualTo("no-store");
        verify(chain).doFilter(issue, issueResponse);
        verifyNoMoreInteractions(chain);
        verifyNoInteractions(sessions, mappings);
        verify(errors).resolveException(login, loginResponse, null, failure);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(bean);
        return provider;
    }

    private void mapped(RequestMethod method) {
        var options = new RequestMappingInfo.BuilderConfiguration();
        options.setPatternParser(org.springframework.web.util.pattern.PathPatternParser.defaultInstance);
        var info = RequestMappingInfo.paths("/api/v1/reviews/{id}")
                .methods(method)
                .options(options)
                .build();
        when(mappings.getHandlerMethods()).thenReturn(Map.of(info, mock(HandlerMethod.class)));
    }
}
