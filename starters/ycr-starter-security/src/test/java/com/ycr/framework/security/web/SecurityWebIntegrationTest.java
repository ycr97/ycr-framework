package com.ycr.framework.security.web;

import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.resolver.UserContextResolveRequest;
import com.ycr.framework.context.resolver.UserContextResolver;
import com.ycr.framework.core.model.R;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.annotation.RequireRole;
import com.ycr.framework.security.exception.AuthException;
import com.ycr.framework.security.util.SecurityUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 无 Sa-Token、无 Redis、无 Data-MP 的独立 Security Web 消费者集成测试（验证 A2）。
 */
@SpringBootTest(
        classes = SecurityWebIntegrationTest.TestApplication.class,
        properties = {
                "ycr.security.route-protection-enabled=true",
                "ycr.security.permit-paths[0]=/public/**",
                "ycr.security.permit-paths[1]=/error",
                "spring.main.banner-mode=off"
        })
@AutoConfigureMockMvc
class SecurityWebIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DemoController controller;

    @Test
    @DisplayName("独立Security消费者在无SaToken与Redis类路径下应完成路由保护与注解授权")
    void independentSecurityConsumerShouldWorkWithoutSaTokenOrRedis() throws Exception {
        ClassLoader cl = getClass().getClassLoader();
        assertThat(ClassUtils.isPresent("cn.dev33.satoken.stp.StpUtil", cl)).isFalse();
        assertThat(ClassUtils.isPresent("org.redisson.api.RedissonClient", cl)).isFalse();
        assertThat(ClassUtils.isPresent("com.baomidou.mybatisplus.core.mapper.BaseMapper", cl)).isFalse();

        // 1. 公开路径允许匿名访问
        mockMvc.perform(get("/public/ping"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("pong"));

        // 2. 公开路径上的 @RequirePermission 注解授权仍必须生效
        mockMvc.perform(get("/public/annotated"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));

        // 3. 未认证访问受保护入口 -> 401
        mockMvc.perform(get("/api/private"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));

        // 4. 客户端伪造 X-User-Id / X-User-Roles 裸头 -> 不被信任，仍返回 401
        mockMvc.perform(get("/api/private")
                        .header("X-User-Id", "999")
                        .header("X-User-Roles", "ADMIN"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));

        // 5. 合法受信身份访问受保护入口与权限接口 -> 200；缺权限 -> 403 且业务未执行
        mockMvc.perform(get("/api/private").header("X-Test-Verified-Subject", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("1001"));

        mockMvc.perform(get("/api/orders").header("X-Test-Verified-Subject", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("orders"));

        DemoController rawController = AopTestUtils.getTargetObject(controller);
        int before = rawController.adminCalls.get();
        mockMvc.perform(get("/api/admin").header("X-Test-Verified-Subject", "alice"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUTH_FORBIDDEN"));
        assertThat(rawController.adminCalls.get()).isEqualTo(before);

        // 6. 会话校验器拦截已撤销会话 -> 401
        mockMvc.perform(get("/api/private").header("X-Test-Verified-Subject", "revoked"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));

        assertThat(UserContextHolder.get()).isNull();
    }

    @Test
    @DisplayName("仅合法CORS预检请求绕过路由认证且普通OPTIONS请求必须被拒绝")
    void legalCorsPreflightShouldPassWhilePlainOptionsShouldBeRejected() throws Exception {
        mockMvc.perform(options("/api/private")
                        .header(HttpHeaders.ORIGIN, "https://client.example")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "X-Test-Verified-Subject"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://client.example"));

        mockMvc.perform(options("/api/private"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_UNAUTHORIZED"));
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {

        @Bean
        UserContextResolver testVerifiedResolver() {
            return new UserContextResolver() {
                @Override
                public boolean supports(UserContextResolveRequest request) {
                    return true;
                }

                @Override
                public UserContext resolve(UserContextResolveRequest request) {
                    String subject = request.getRequest().getHeader("X-Test-Verified-Subject");
                    if ("alice".equals(subject)) {
                        UserContext user = new UserContext();
                        user.setUserId(1001L);
                        user.setUsername("alice");
                        user.setRoles(Set.of("USER"));
                        user.setPermissions(Set.of("order:read"));
                        user.setSource("VERIFIED_TEST");
                        return user;
                    }
                    if ("revoked".equals(subject)) {
                        UserContext user = new UserContext();
                        user.setUserId(2002L);
                        user.setUsername("revoked");
                        user.setSource("REVOKED_SESSION");
                        return user;
                    }
                    return null;
                }
            };
        }

        @Bean
        SecuritySessionValidator testSessionValidator() {
            return (userContext, request) -> {
                if ("REVOKED_SESSION".equals(userContext.getSource())) {
                    throw new AuthException("会话已撤销");
                }
            };
        }

        @Bean
        WebMvcConfigurer corsConfigurer() {
            return new WebMvcConfigurer() {
                @Override
                public void addCorsMappings(CorsRegistry registry) {
                    registry.addMapping("/**")
                            .allowedOriginPatterns("https://client.example")
                            .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                            .allowedHeaders("*");
                }
            };
        }

        @Bean
        DemoController demoController() {
            return new DemoController();
        }
    }

    @RestController
    static class DemoController {

        final AtomicInteger adminCalls = new AtomicInteger();

        @GetMapping("/public/ping")
        R<String> ping() {
            return R.ok("pong");
        }

        @GetMapping("/public/annotated")
        @RequirePermission("order:read")
        R<String> publicAnnotated() {
            return R.ok("secret");
        }

        @RequestMapping(path = "/api/private", method = {RequestMethod.GET, RequestMethod.OPTIONS})
        R<String> privateEndpoint() {
            return R.ok(String.valueOf(SecurityUtils.getUserId()));
        }

        @GetMapping("/api/orders")
        @RequirePermission("order:read")
        R<String> orders() {
            return R.ok("orders");
        }

        @GetMapping("/api/admin")
        @RequireRole("ADMIN")
        R<String> admin() {
            adminCalls.incrementAndGet();
            return R.ok("admin");
        }
    }
}
