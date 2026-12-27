package com.ycr.framework.context.filter;

import com.ycr.framework.context.constant.ContextMdcConstants;
import com.ycr.framework.context.enums.UserContextSource;
import com.ycr.framework.context.exception.ContextAuthException;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.resolver.UserContextResolveRequest;
import com.ycr.framework.context.resolver.UserContextResolver;
import com.ycr.framework.context.resolver.UserContextResolverChain;
import com.ycr.framework.trace.util.TraceUtils;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上下文过滤器本地生命周期与 Filter 阶段失败语义测试。
 */
class ContextFilterTest {

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
        MDC.clear();
    }

    private ContextFilter filter(UserContextResolver resolver) {
        return new ContextFilter(new UserContextResolverChain(List.of(resolver)));
    }

    private UserContextResolver fixedResolver(UserContext resolvedUser) {
        return new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return true;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                return resolvedUser;
            }
        };
    }

    private UserContext verifiedUser(Long userId, Long tenantId, String tenantCode) {
        UserContext user = new UserContext();
        user.setUserId(userId);
        user.setUsername("user-" + userId);
        user.setNickname("User " + userId);
        user.setRoles(Set.of("admin", "user"));
        user.setPermissions(Set.of("order:create", "order:update"));
        user.setDeptId(9L);
        user.setTenantId(tenantId);
        user.setTenantCode(tenantCode);
        user.setClientId("web");
        user.setSource(UserContextSource.TOKEN.name());
        return user;
    }

    @Test
    @DisplayName("本地解析成功时应绑定已验证用户与租户上下文忽略冲突外部头并在请求结束后清理")
    void shouldBindVerifiedContextIgnoreConflictingHeadersAndClearAfterRequest() throws Exception {
        ContextFilter filter = filter(fixedResolver(verifiedUser(100L, 1L, "tenant-a")));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
        request.addHeader(TraceUtils.HEADER_TRACE_ID, "trace-1");
        request.addHeader("X-User-Id", "999");
        request.addHeader("X-Tenant-Id", "888");
        request.addHeader("X-Tenant-Code", "tenant-evil");

        AtomicReference<UserContext> seenUser = new AtomicReference<>();
        AtomicReference<TenantContext> seenTenant = new AtomicReference<>();
        FilterChain chain = (req, resp) -> {
            seenUser.set(UserContextHolder.get());
            seenTenant.set(TenantContextHolder.get());
            assertEquals("100", MDC.get(ContextMdcConstants.USER_ID));
            assertEquals("1", MDC.get(ContextMdcConstants.TENANT_ID));
            assertEquals("web", MDC.get(ContextMdcConstants.CLIENT_ID));
        };

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertNotNull(seenUser.get());
        assertEquals(100L, seenUser.get().getUserId());
        assertNotNull(seenTenant.get());
        assertEquals(1L, seenTenant.get().getTenantId());
        assertEquals("tenant-a", seenTenant.get().getTenantCode());

        assertNull(UserContextHolder.get());
        assertNull(TenantContextHolder.get());
        assertNull(AuthorizedOperationContextHolder.current());
        assertNull(MDC.get(ContextMdcConstants.USER_ID));
        assertNull(MDC.get(ContextMdcConstants.TENANT_ID));
        assertNull(MDC.get(ContextMdcConstants.CLIENT_ID));
    }

    @Test
    @DisplayName("Filter阶段认证失败应直接返回401统一R结构且不进入下游也不泄露原始Token")
    void shouldWriteUniform401ResponseAtFilterStageWithoutInvokingDownstream() throws Exception {
        ContextFilter filter = filter(new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return true;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                throw new ContextAuthException("认证凭据已失效或无效");
            }
        });
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/public");
        request.addHeader("Authorization", "Bearer super-secret-token-value");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean downstreamInvoked = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, resp) -> downstreamInvoked.set(true));

        assertFalse(downstreamInvoked.get());
        assertEquals(401, response.getStatus());
        assertTrue(response.getContentType().startsWith("application/json"));
        String body = response.getContentAsString();
        assertTrue(body.contains("\"code\":\"AUTH_UNAUTHORIZED\""));
        assertTrue(body.contains("\"success\":false"));
        assertFalse(body.contains("super-secret-token-value"));
        assertNull(UserContextHolder.get());
        assertNull(TenantContextHolder.get());
    }

    @Test
    @DisplayName("响应已提交时认证失败处理器不得重复写入响应体")
    void shouldNotWriteAgainWhenResponseAlreadyCommitted() throws Exception {
        DefaultContextAuthFailureHandler handler = new DefaultContextAuthFailureHandler();
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(503);
        response.getWriter().write("already-written");
        response.flushBuffer();

        handler.handle(new MockHttpServletRequest("GET", "/api/orders"), response,
                new ContextAuthException("invalid"));

        assertEquals(503, response.getStatus());
        assertEquals("already-written", response.getContentAsString());
    }

    @Test
    @DisplayName("身份校验依赖故障时不得伪装为401必须继续向外层传播并清理上下文")
    void shouldPropagateDependencyFailureWithoutConvertingTo401() {
        UserContextHolder.set(verifiedUser(1L, 1L, "stale"));
        ContextFilter filter = filter(new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return true;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                throw new IllegalStateException("redis connection refused");
            }
        });
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThrows(IllegalStateException.class,
                () -> filter.doFilter(new MockHttpServletRequest("GET", "/api/orders"), response,
                        (req, resp) -> {
                        }));
        assertNull(UserContextHolder.get());
        assertNull(TenantContextHolder.get());
    }

    @Test
    @DisplayName("同线程连续不同租户与用户请求以及异常退出后均不得串号且保留外部APMTrace")
    void shouldIsolateConsecutiveRequestsAndPreserveExternalTrace() throws Exception {
        MDC.put("traceId", "external-apm-trace");
        ContextFilter firstFilter = filter(fixedResolver(verifiedUser(101L, 10L, "t-10")));
        ContextFilter secondFilter = filter(fixedResolver(verifiedUser(202L, 20L, "t-20")));

        firstFilter.doFilter(new MockHttpServletRequest("GET", "/api/a"), new MockHttpServletResponse(),
                (req, resp) -> {
                    assertEquals(101L, UserContextHolder.getUserId());
                    assertEquals(10L, TenantContextHolder.getTenantId());
                    assertEquals("t-10", TenantContextHolder.get().getTenantCode());
                    AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("order:read"));
                });
        assertNull(UserContextHolder.get());
        assertNull(TenantContextHolder.get());
        assertNull(AuthorizedOperationContextHolder.current());

        assertThrows(RuntimeException.class, () ->
                secondFilter.doFilter(new MockHttpServletRequest("GET", "/api/b"), new MockHttpServletResponse(),
                        (req, resp) -> {
                            assertEquals(202L, UserContextHolder.getUserId());
                            assertEquals(20L, TenantContextHolder.getTenantId());
                            assertEquals("t-20", TenantContextHolder.get().getTenantCode());
                            assertNull(AuthorizedOperationContextHolder.current());
                            throw new RuntimeException("biz failure");
                        }));
        assertNull(UserContextHolder.get());
        assertNull(TenantContextHolder.get());
        assertEquals("external-apm-trace", MDC.get("traceId"));
    }

    @Test
    @DisplayName("身份恢复阶段依赖异常由专用处理器返回503且不误拦截下游业务异常")
    void shouldDelegateIdentityResolutionDependencyFailureWithoutInterceptingDownstreamErrors() throws Exception {
        AtomicBoolean handledResolution = new AtomicBoolean(false);
        ContextResolutionErrorHandler errorHandler = (req, resp, ex) -> {
            handledResolution.set(true);
            resp.setStatus(503);
            resp.setHeader("Cache-Control", "no-store");
            resp.getWriter().write("{\"code\":\"AUTH_UNAVAILABLE\"}");
            return true;
        };

        // 1. 身份恢复阶段抛依赖异常 -> 由 resolutionErrorHandler 处理并返回 503，不进入下游，上下文无残留
        ContextFilter failingRestoreFilter = new ContextFilter(
                new UserContextResolverChain(List.of(new UserContextResolver() {
                    @Override
                    public boolean supports(UserContextResolveRequest request) {
                        return true;
                    }

                    @Override
                    public UserContext resolve(UserContextResolveRequest request) {
                        throw new IllegalStateException("redis timeout during restore");
                    }
                })),
                new com.ycr.framework.context.servlet.ServletContextBinder(),
                new DefaultContextAuthFailureHandler(),
                errorHandler);
        UserContextHolder.set(verifiedUser(1L, 1L, "stale"));
        MockHttpServletResponse restoreResp = new MockHttpServletResponse();
        AtomicBoolean downstreamCalled = new AtomicBoolean(false);
        failingRestoreFilter.doFilter(new MockHttpServletRequest("GET", "/api/status"), restoreResp,
                (req, resp) -> downstreamCalled.set(true));

        assertTrue(handledResolution.get());
        assertFalse(downstreamCalled.get());
        assertEquals(503, restoreResp.getStatus());
        assertEquals("no-store", restoreResp.getHeader("Cache-Control"));
        assertTrue(restoreResp.getContentAsString().contains("AUTH_UNAVAILABLE"));
        assertNull(UserContextHolder.get());
        assertNull(TenantContextHolder.get());

        // 2. 身份恢复成功但下游业务抛出依赖异常 -> 不得被 resolutionErrorHandler 误截获，继续原样抛出
        handledResolution.set(false);
        ContextFilter downstreamFailFilter = new ContextFilter(
                new UserContextResolverChain(List.of(fixedResolver(null))),
                new com.ycr.framework.context.servlet.ServletContextBinder(),
                new DefaultContextAuthFailureHandler(),
                errorHandler);
        MockHttpServletResponse downstreamResp = new MockHttpServletResponse();
        assertThrows(IllegalStateException.class, () ->
                downstreamFailFilter.doFilter(new MockHttpServletRequest("GET", "/api/public-data"), downstreamResp,
                        (req, resp) -> {
                            throw new IllegalStateException("downstream db failure");
                        }));
        assertFalse(handledResolution.get());
        assertNull(UserContextHolder.get());
    }
}
