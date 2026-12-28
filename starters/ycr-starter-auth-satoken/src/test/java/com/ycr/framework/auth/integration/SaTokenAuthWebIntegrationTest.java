package com.ycr.framework.auth.integration;

import cn.dev33.satoken.stp.StpUtil;
import com.ycr.framework.auth.session.SaTokenSessionManager;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.resolver.ContextCredentialSkipPolicy;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.exception.AuthException;
import com.ycr.framework.security.util.SecurityUtils;
import com.ycr.framework.trace.util.TraceUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(
        classes = SaTokenAuthWebIntegrationTest.TestApplication.class,
        properties = {
                "ycr.security.route-protection-enabled=true",
                "ycr.security.permit-paths[0]=/login",
                "ycr.security.permit-paths[1]=/public",
                "ycr.security.permit-paths[2]=/error",
                "ycr.auth.satoken.enabled=true",
                "ycr.auth.satoken.auth-domain=web-integration-test",
                "spring.main.banner-mode=off"
        })
@AutoConfigureMockMvc
class SaTokenAuthWebIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TestController testController;

    @Test
    @DisplayName("默认端点门禁应覆盖登录、上下文与租户恢复、方法鉴权与登出失效")
    void authenticatedEndpointPolicyShouldCompleteTheSessionLifecycle() throws Exception {
        assertThat(StpUtil.getStpLogic().getLoginType()).isEqualTo("web-integration-test");

        mockMvc.perform(get("/private"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/public"))
                .andExpect(status().isOk())
                .andExpect(content().string("public"));

        String token = mockMvc.perform(post("/login").param("password", "secret"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();

        mockMvc.perform(get("/private")
                        .header("Authorization", "Bearer " + token)
                        .header("X-User-Id", "9999")
                        .header("X-Tenant-Id", "9999")
                        .header("X-Tenant-Code", "evil-tenant"))
                .andExpect(status().isOk())
                .andExpect(content().string("1001:42:tenant-42"));

        mockMvc.perform(get("/orders").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(content().string("orders"));

        mockMvc.perform(get("/admin").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/private").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));

        assertThat(UserContextHolder.get()).isNull();
        assertThat(TenantContextHolder.get()).isNull();
    }

    @Test
    @DisplayName("身份解析三态：公开与受保护入口携带格式错误或已撤销凭据均返回401且不执行业务，仅精确重新登录入口豁免旧Token")
    void triStateResolutionAndReloginExemptionShouldEnforceStrictSemantics() throws Exception {
        String staleToken = mockMvc.perform(post("/login").param("password", "secret"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        mockMvc.perform(post("/logout").header("Authorization", "Bearer " + staleToken))
                .andExpect(status().isOk());

        int beforePublicHits = testController.publicHits();

        // 1. 普通公开入口携带格式错误或已撤销 Token -> 必须 401，绝不静默降级匿名
        mockMvc.perform(get("/public").header("Authorization", "Basic bad-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));
        mockMvc.perform(get("/public").header("Authorization", "Bearer " + staleToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));
        assertThat(testController.publicHits()).isEqualTo(beforePublicHits);

        // 2. 受保护入口携带格式错误或空白 Token -> 401
        mockMvc.perform(get("/private").header("Authorization", "Bearer   "))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));

        // 3. 精确重新登录入口携带残留旧 Token + 正确密码 -> 允许重新登录签发新 Token
        String refreshedToken = mockMvc.perform(post("/login")
                        .param("password", "secret")
                        .header("Authorization", "Bearer " + staleToken))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(refreshedToken).isNotBlank().isNotEqualTo(staleToken);
        mockMvc.perform(get("/private").header("Authorization", "Bearer " + refreshedToken))
                .andExpect(status().isOk());

        // 4. 精确重新登录入口携带残留旧 Token + 错误密码 -> 仍按登录规则拒绝
        mockMvc.perform(post("/login")
                        .param("password", "wrong")
                        .header("Authorization", "Bearer " + staleToken))
                .andExpect(status().isUnauthorized());

        // 5. 同路径不同方法或相似路径不得获得豁免
        mockMvc.perform(get("/login").header("Authorization", "Bearer " + staleToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));
        mockMvc.perform(post("/login/extra").header("Authorization", "Bearer " + staleToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));

        // 6. 外部已存在 TraceId 在请求结束后不被错误清除
        TraceUtils.setTraceId("external-apm-trace-id");
        try {
            mockMvc.perform(get("/public"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(TraceUtils.HEADER_TRACE_ID, "external-apm-trace-id"));
            assertThat(TraceUtils.getTraceId()).isEqualTo("external-apm-trace-id");
        } finally {
            TraceUtils.removeTraceId();
        }
    }

    @Test
    @DisplayName("CORS预检请求应绕过登录门禁")
    void corsPreflightShouldBypassLoginInterceptor() throws Exception {
        mockMvc.perform(options("/private")
                        .header(HttpHeaders.ORIGIN, "https://frontend.example")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, HttpHeaders.AUTHORIZATION))
                .andExpect(status().isOk())
                .andExpect(header().string(
                        HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN,
                        "https://frontend.example"));
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {

        @Bean
        ContextCredentialSkipPolicy reloginSkipPolicy() {
            return request -> "POST".equalsIgnoreCase(request.getMethod())
                    && "/login".equals(request.getRequestURI());
        }

        @Bean
        WebMvcConfigurer corsConfigurer() {
            return new WebMvcConfigurer() {
                @Override
                public void addCorsMappings(CorsRegistry registry) {
                    registry.addMapping("/**")
                            .allowedOriginPatterns("https://frontend.example")
                            .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                            .allowedHeaders("*");
                }
            };
        }

        @Bean
        TestController testController(SaTokenSessionManager sessionManager) {
            return new TestController(sessionManager);
        }
    }

    @RestController
    static class TestController {

        private final SaTokenSessionManager sessionManager;
        private final AtomicInteger publicHits = new AtomicInteger();

        TestController(SaTokenSessionManager sessionManager) {
            this.sessionManager = sessionManager;
        }

        int publicHits() {
            return publicHits.get();
        }

        @PostMapping("/login")
        String login(@RequestParam(defaultValue = "secret") String password) {
            if (!"secret".equals(password)) {
                throw new AuthException("用户名或密码错误");
            }
            UserContext userContext = new UserContext();
            userContext.setUserId(1001L);
            userContext.setUsername("alice");
            userContext.setTenantId(42L);
            userContext.setTenantCode("tenant-42");
            userContext.setRoles(Set.of("user"));
            userContext.setPermissions(Set.of("order:read"));
            return sessionManager.login(userContext).getTokenValue();
        }

        @PostMapping("/logout")
        String logout() {
            sessionManager.logout();
            return "logout";
        }

        @GetMapping("/public")
        String publicEndpoint() {
            publicHits.incrementAndGet();
            return "public";
        }

        @GetMapping("/private")
        String privateEndpoint() {
            TenantContext tenant = TenantContextHolder.get();
            return SecurityUtils.getUserId() + ":"
                    + (tenant == null ? "null" : tenant.getTenantId() + ":" + tenant.getTenantCode());
        }

        @GetMapping("/orders")
        @RequirePermission("order:read")
        String orders() {
            return "orders";
        }

        @GetMapping("/admin")
        @RequirePermission("admin:access")
        String admin() {
            return "admin";
        }
    }
}
