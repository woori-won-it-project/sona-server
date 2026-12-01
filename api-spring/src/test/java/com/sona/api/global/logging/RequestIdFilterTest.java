package com.sona.api.global.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestIdFilterTest {

    private final RequestIdFilter filter = new RequestIdFilter();

    @Test
    void 들어온_요청_ID를_로그와_응답_헤더에_그대로_쓴다() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/v1/reviews");
        request.addHeader("X-Request-Id", "front-abc_123.4");
        var response = new MockHttpServletResponse();
        var seen = new AtomicReference<String>();

        filter.doFilter(request, response, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                seen.set(MDC.get("requestId"));
            }
        });

        assertThat(seen.get()).isEqualTo("front-abc_123.4");
        assertThat(response.getHeader("X-Request-Id")).isEqualTo("front-abc_123.4");
        assertThat(MDC.get("requestId")).as("요청이 끝나면 MDC 에서 지운다").isNull();
    }

    @Test
    void 요청_ID가_없으면_새로_만든다() throws Exception {
        var response = new MockHttpServletResponse();
        var seen = new AtomicReference<String>();

        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/reviews"), response, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                seen.set(MDC.get("requestId"));
            }
        });

        assertThat(seen.get()).isNotBlank().isEqualTo(response.getHeader("X-Request-Id"));
    }

    @Test
    void 위험하거나_긴_값은_버리고_새로_만든다() throws Exception {
        for (String bad : new String[] {"abc\nforged log line", "a b", "x".repeat(65), ""}) {
            var request = new MockHttpServletRequest("GET", "/api/v1/reviews");
            request.addHeader("X-Request-Id", bad);
            var response = new MockHttpServletResponse();

            filter.doFilter(request, response, new MockFilterChain());

            assertThat(response.getHeader("X-Request-Id"))
                    .as(bad)
                    .isNotEqualTo(bad)
                    .matches("[0-9a-f-]{36}");
        }
    }
}
