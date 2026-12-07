package com.morales.chemicallab.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.filter.CorsFilter;

import static org.assertj.core.api.Assertions.assertThat;

/** Preflight del navegador con la configuración CORS real, con frontend y backend en orígenes distintos. */
class CorsPreflightTest {
    private static final String FRONTEND = "https://frontend.example";
    private static final String BOARD = "/api/institutions/1/classes/1/whiteboards/v1/teacher";

    @Test
    void whiteboardCommandMayCarryTheIdempotencyKey() throws Exception {
        var response = preflight(FRONTEND, "authorization,content-type,idempotency-key");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo(FRONTEND);
        assertThat(response.getHeader("Access-Control-Allow-Headers").toLowerCase().split(",\\s*"))
                .containsExactlyInAnyOrder("authorization", "content-type", "idempotency-key");
    }

    @Test
    void otherOriginsStayRejected() throws Exception {
        var response = preflight("https://otro.example", "authorization,content-type,idempotency-key");

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
    }

    @Test
    void unlistedHeadersAreNotAllowed() throws Exception {
        assertThat(preflight(FRONTEND, "x-no-permitida").getStatus()).isEqualTo(403);
        assertThat(preflight(FRONTEND, "authorization,x-no-permitida").getHeader("Access-Control-Allow-Headers"))
                .isEqualToIgnoringCase("authorization");
    }

    private static MockHttpServletResponse preflight(String origin, String headers) throws Exception {
        var config = new SecurityConfig(null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(config, "allowedOrigins", FRONTEND);
        var request = new MockHttpServletRequest("OPTIONS", BOARD);
        request.addHeader("Origin", origin);
        request.addHeader("Access-Control-Request-Method", "POST");
        request.addHeader("Access-Control-Request-Headers", headers);
        var response = new MockHttpServletResponse();
        new CorsFilter(config.corsConfigurationSource()).doFilter(request, response, new MockFilterChain());
        return response;
    }
}
