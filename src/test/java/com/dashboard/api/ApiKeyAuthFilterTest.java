package com.dashboard.api;

import com.dashboard.api.config.ApiKeyAuthFilter;
import com.dashboard.api.events.AppRegistry;
import com.dashboard.api.security.AuthenticatedClient;
import com.dashboard.api.security.ClientKeyMap;
import com.dashboard.api.security.ClientRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ApiKeyAuthFilterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AppRegistry APPS =
            new AppRegistry(new DefaultResourceLoader(), MAPPER, "classpath:apps.json");
    private static final ClientRegistry CLIENTS =
            new ClientRegistry(new DefaultResourceLoader(), MAPPER, APPS, "classpath:clients.json");

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private ApiKeyAuthFilter filterWithEnv(MockEnvironment env) {
        ClientKeyMap keyMap = new ClientKeyMap(MAPPER, "{}", "");
        return new ApiKeyAuthFilter(env, CLIENTS, keyMap, APPS, "owner@example.com");
    }

    @Test
    void skipsPublicPathsAndProtectsApiPaths() throws Exception {
        MockEnvironment env = new MockEnvironment().withProperty("dashboard.api-key", "owner-key");
        ApiKeyAuthFilter filter = filterWithEnv(env);
        FilterChain chain = mock(FilterChain.class);

        for (String path : new String[]{"/", "/health", "/error", "/swagger-ui/index.html", "/v3/api-docs", "/actuator/health"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, chain);
            assertThat(res.getStatus()).isEqualTo(200);
        }

        MockHttpServletRequest protectedReq = new MockHttpServletRequest("GET", "/api/v1/audit/logs");
        MockHttpServletResponse protectedRes = new MockHttpServletResponse();
        filter.doFilter(protectedReq, protectedRes, chain);
        assertThat(protectedRes.getStatus()).isEqualTo(401);
        assertThat(protectedRes.getContentAsString()).contains("Unauthorized");
    }

    @Test
    void authenticatesConfiguredOwnerKeyAndPopulatesSecurityContext() throws Exception {
        MockEnvironment env = new MockEnvironment().withProperty("dashboard.api-key", "owner-secret-token");
        ApiKeyAuthFilter filter = filterWithEnv(env);
        FilterChain chain = mock(FilterChain.class);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/audit/logs");
        req.addHeader("Authorization", "Bearer owner-secret-token");
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        AuthenticatedClient client =
                (AuthenticatedClient) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        assertThat(client.isCrossApp()).isTrue();
    }

    @Test
    void rejectsWrongBearerTokenAndNonBearerAuth() throws Exception {
        MockEnvironment env = new MockEnvironment().withProperty("dashboard.api-key", "owner-secret-token");
        ApiKeyAuthFilter filter = filterWithEnv(env);
        FilterChain chain = mock(FilterChain.class);

        MockHttpServletRequest wrongToken = new MockHttpServletRequest("GET", "/api/v1/reports");
        wrongToken.addHeader("Authorization", "Bearer wrong");
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        filter.doFilter(wrongToken, res1, chain);
        assertThat(res1.getStatus()).isEqualTo(401);

        MockHttpServletRequest basicAuth = new MockHttpServletRequest("GET", "/api/v1/reports");
        basicAuth.addHeader("Authorization", "Basic dXNlcjpwYXNz");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilter(basicAuth, res2, chain);
        assertThat(res2.getStatus()).isEqualTo(401);

        verifyNoInteractions(chain);
    }
}
