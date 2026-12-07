package com.sona.api.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.swagger.v3.oas.models.*;
import io.swagger.v3.oas.models.responses.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class OpenApiAuthenticationUnitTest {
    @Test
    void documentsCookieAndMethodSpecificAuthenticationContracts() {
        var config = new OpenApiConfig();
        var env = new MockEnvironment();
        var api = config.sonaOpenApi(env);
        var csrf = operation();
        var login = operation();
        var refresh = operation();
        var logout = operation();
        var list = operation();
        var remove = operation();
        api.paths(new Paths()
                .addPathItem("/api/v1/auth/csrf", new PathItem().get(csrf))
                .addPathItem("/api/v1/auth/login", new PathItem().post(login))
                .addPathItem("/api/v1/auth/refresh", new PathItem().post(refresh))
                .addPathItem("/api/v1/auth/logout", new PathItem().post(logout))
                .addPathItem("/api/v1/reviews", new PathItem().get(list).delete(remove)));

        config.authenticationOperations(env).customise(api);

        assertThat(api.getSecurity())
                .singleElement()
                .satisfies(item -> assertThat(item).containsKey("cookieAuth"));
        assertThat(api.getComponents().getSecuritySchemes().get("cookieAuth").getName())
                .isEqualTo("accessToken");
        assertThat(api.getComponents().getSecuritySchemes().get("refreshCookie").getName())
                .isEqualTo("refreshToken");
        assertThat(csrf.getSecurity()).isEmpty();
        assertThat(csrf.getResponses()).containsOnlyKeys("204", "500");
        assertThat(login.getSecurity()).isEmpty();
        assertThat(login.getResponses()).containsKeys("200", "400", "401", "403", "500");
        assertThat(refresh.getSecurity())
                .singleElement()
                .satisfies(item -> assertThat(item).containsKey("refreshCookie"));
        assertThat(logout.getSecurity()).isEmpty();
        assertThat(logout.getResponses().get("200").getHeaders()).containsKey("Set-Cookie");
        assertThat(list.getResponses()).containsKeys("200", "401").doesNotContainKey("403");
        assertThat(remove.getParameters()).singleElement().satisfies(p -> {
            assertThat(p.getName()).isEqualTo("X-XSRF-TOKEN");
            assertThat(p.getRequired()).isTrue();
        });
        assertThat(remove.getResponses()
                        .get("403")
                        .getContent()
                        .get("application/json")
                        .getSchema()
                        .get$ref())
                .isEqualTo("#/components/schemas/ErrorResponse");
    }

    @Test
    void mockDocumentsBearerWithoutCookieErrorsAndHealthIsPublic() {
        var config = new OpenApiConfig();
        var env = new MockEnvironment();
        env.setActiveProfiles("mock");
        var api = config.sonaOpenApi(env);
        var health = operation();
        var remove = operation();
        api.paths(new Paths()
                .addPathItem("/api/health", new PathItem().get(health))
                .addPathItem("/api/v1/reviews", new PathItem().delete(remove)));
        config.authenticationOperations(env).customise(api);

        assertThat(health.getSecurity()).isEmpty();
        assertThat(api.getComponents().getSecuritySchemes()).containsOnlyKeys("bearerAuth");
        assertThat(remove.getParameters()).isNull();
        assertThat(remove.getResponses()).containsOnlyKeys("200");
    }

    private static Operation operation() {
        return new Operation().responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")));
    }
}
