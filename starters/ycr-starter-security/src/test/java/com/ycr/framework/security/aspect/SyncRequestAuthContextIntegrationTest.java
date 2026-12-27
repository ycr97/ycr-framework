package com.ycr.framework.security.aspect;

import com.ycr.framework.context.enums.UserContextSource;
import com.ycr.framework.context.filter.ContextFilter;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.resolver.UserContextResolveRequest;
import com.ycr.framework.context.resolver.UserContextResolver;
import com.ycr.framework.context.resolver.UserContextResolverChain;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.autoconfigure.SecurityAutoConfiguration;
import com.ycr.framework.trace.filter.TraceFilter;
import com.ycr.framework.trace.util.TraceUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.AopTestUtils;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 同步请求认证上下文与操作依据闭环集成测试。
 */
class SyncRequestAuthContextIntegrationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class, SecurityAutoConfiguration.class))
            .withPropertyValues("ycr.security.enabled=true")
            .withUserConfiguration(TestConfig.class);

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
        TraceUtils.removeTraceId();
        TraceUtils.removeRequestId();
    }

    @Test
    @DisplayName("请求链路应还原本地身份上下文、执行鉴权建立操作依据并在请求结束后彻底清除")
    void shouldRestoreContextAuthorizeAndCleanAllHolders() throws Exception {
        runner.run(context -> {
            TraceFilter traceFilter = new TraceFilter(
                    TraceUtils.HEADER_TRACE_ID,
                    TraceUtils.HEADER_REQUEST_ID);
            ContextFilter contextFilter = new ContextFilter(resolverChain());
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
            request.addHeader(TraceUtils.HEADER_TRACE_ID, "trace-integration");
            request.addHeader("Authorization", "Bearer local-valid-token");
            MockHttpServletResponse response = new MockHttpServletResponse();
            TestService service = context.getBean(TestService.class);
            TestService rawTarget = AopTestUtils.getTargetObject(service);

            traceFilter.doFilter(request, response, (traceReq, traceResp) ->
                    contextFilter.doFilter(traceReq, traceResp, (contextReq, contextResp) -> {
                        assertEquals(1001L, UserContextHolder.getUserId());
                        assertEquals(10L, TenantContextHolder.get().getTenantId());
                        assertEquals("tenant-a", TenantContextHolder.get().getTenantCode());
                        assertEquals("created", service.create());
                        assertNotNull(rawTarget.observedOperation.get());
                        assertTrue(rawTarget.observedOperation.get().isUnique());
                        assertEquals("order:create", rawTarget.observedOperation.get().permissionCode());
                        assertNull(AuthorizedOperationContextHolder.current());
                    }));

            assertNull(UserContextHolder.get());
            assertNull(TenantContextHolder.get());
            assertNull(AuthorizedOperationContextHolder.current());
            assertNull(TraceUtils.getTraceId());
        });
    }

    private UserContextResolverChain resolverChain() {
        UserContextResolver localTokenResolver = new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return true;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                if (!"Bearer local-valid-token".equals(request.getRequest().getHeader("Authorization"))) {
                    return null;
                }
                UserContext user = new UserContext();
                user.setUserId(1001L);
                user.setUsername("alice");
                user.setTenantId(10L);
                user.setTenantCode("tenant-a");
                user.setRoles(Set.of("admin"));
                user.setPermissions(Set.of("order:create"));
                user.setSource(UserContextSource.TOKEN.name());
                return user;
            }
        };
        return new UserContextResolverChain(List.of(localTokenResolver));
    }

    @Configuration
    static class TestConfig {

        @Bean
        TestService testService() {
            return new TestService();
        }
    }

    static class TestService {

        final AtomicReference<AuthorizedOperationContext> observedOperation = new AtomicReference<>();

        @RequirePermission("order:create")
        public String create() {
            observedOperation.set(AuthorizedOperationContextHolder.current());
            return "created";
        }
    }
}
