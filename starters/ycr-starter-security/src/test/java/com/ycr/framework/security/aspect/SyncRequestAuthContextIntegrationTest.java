package com.ycr.framework.security.aspect;

import com.ycr.framework.context.autoconfigure.ContextProperties;
import com.ycr.framework.context.constant.ContextHeaderConstants;
import com.ycr.framework.context.enums.SecurityMode;
import com.ycr.framework.context.filter.ContextFilter;
import com.ycr.framework.context.holder.AppContextHolder;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.resolver.SignedHeaderUserContextResolver;
import com.ycr.framework.context.resolver.UserContextResolver;
import com.ycr.framework.context.resolver.UserContextResolverChain;
import com.ycr.framework.context.sign.ContextHeaderSigner;
import com.ycr.framework.context.sign.ContextHeaderSnapshot;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 同步请求认证上下文与操作依据闭环集成测试。
 */
class SyncRequestAuthContextIntegrationTest {

    private static final String SECRET = "integration-secret";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class, SecurityAutoConfiguration.class))
            .withPropertyValues("ycr.security.enabled=true")
            .withUserConfiguration(TestConfig.class);

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        AppContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
        TraceUtils.removeTraceId();
    }

    @Test
    @DisplayName("请求链路应还原上下文、执行鉴权建立操作依据并在请求结束后彻底清除")
    void shouldRestoreContextAuthorizeAndCleanAllHolders() throws Exception {
        runner.run(context -> {
            ContextProperties properties = contextProperties();
            TraceFilter traceFilter = new TraceFilter(
                    ContextHeaderConstants.HEADER_TRACE_ID,
                    TraceUtils.HEADER_REQUEST_ID);
            ContextFilter contextFilter = new ContextFilter(properties, resolverChain(properties));
            MockHttpServletRequest request = signedRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            TestService service = context.getBean(TestService.class);
            TestService rawTarget = AopTestUtils.getTargetObject(service);

            traceFilter.doFilter(request, response, (traceReq, traceResp) ->
                    contextFilter.doFilter(traceReq, traceResp, (contextReq, contextResp) -> {
                        assertEquals(1001L, UserContextHolder.getUserId());
                        assertEquals(10L, TenantContextHolder.get().getTenantId());
                        assertEquals("app-1", AppContextHolder.get().getAppId());
                        assertEquals("created", service.create());
                        assertNotNull(rawTarget.observedOperation.get());
                        assertTrue(rawTarget.observedOperation.get().isUnique());
                        assertEquals("order:create", rawTarget.observedOperation.get().permissionCode());
                        assertNull(AuthorizedOperationContextHolder.current());
                    }));

            assertNull(UserContextHolder.get());
            assertNull(TenantContextHolder.get());
            assertNull(AppContextHolder.get());
            assertNull(AuthorizedOperationContextHolder.current());
            assertNull(TraceUtils.getTraceId());
        });
    }

    private ContextProperties contextProperties() {
        ContextProperties properties = new ContextProperties();
        properties.setSecurityMode(SecurityMode.GATEWAY_TRUST);
        properties.getHeaderSign().setSecret(SECRET);
        properties.getHeaderSign().setAudience("current-service");
        return properties;
    }

    private UserContextResolverChain resolverChain(ContextProperties properties) {
        List<UserContextResolver> resolvers = List.of(
                new SignedHeaderUserContextResolver(properties, new ContextHeaderSigner(), (nonce, ttl) -> false));
        return new UserContextResolverChain(resolvers);
    }

    private MockHttpServletRequest signedRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("GET");
        request.setRequestURI("/api/orders");
        request.addHeader(ContextHeaderConstants.HEADER_TRACE_ID, "trace-integration");
        request.addHeader(ContextHeaderConstants.HEADER_USER_ID, "1001");
        request.addHeader(ContextHeaderConstants.HEADER_USERNAME, "alice");
        request.addHeader(ContextHeaderConstants.HEADER_ROLES, "admin");
        request.addHeader(ContextHeaderConstants.HEADER_PERMISSIONS, "order:create");
        request.addHeader(ContextHeaderConstants.HEADER_TENANT_ID, "10");
        request.addHeader(ContextHeaderConstants.HEADER_TENANT_CODE, "tenant-a");
        request.addHeader(ContextHeaderConstants.HEADER_APP_ID, "app-1");

        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = "integration-nonce";
        request.addHeader(ContextHeaderConstants.HEADER_CONTEXT_TIMESTAMP, timestamp);
        request.addHeader(ContextHeaderConstants.HEADER_CONTEXT_NONCE, nonce);
        request.addHeader(ContextHeaderConstants.HEADER_CONTEXT_AUDIENCE, "current-service");

        ContextHeaderSnapshot snapshot = new ContextHeaderSnapshot();
        snapshot.setMethod("GET");
        snapshot.setPath("/api/orders");
        snapshot.setAudience("current-service");
        snapshot.setTimestamp(timestamp);
        snapshot.setNonce(nonce);
        snapshot.setUserId("1001");
        snapshot.setUsername("alice");
        snapshot.setTenantId("10");
        snapshot.setTenantCode("tenant-a");
        snapshot.setRoles("admin");
        snapshot.setPermissions("order:create");
        snapshot.setAppId("app-1");
        snapshot.setTraceId("trace-integration");
        request.addHeader(ContextHeaderConstants.HEADER_CONTEXT_SIGNATURE,
                new ContextHeaderSigner().sign(snapshot, SECRET));
        return request;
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
