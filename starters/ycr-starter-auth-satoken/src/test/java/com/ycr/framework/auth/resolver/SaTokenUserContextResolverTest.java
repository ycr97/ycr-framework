package com.ycr.framework.auth.resolver;

import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.SaTokenException;
import com.ycr.framework.auth.session.SaTokenSessionManager;
import com.ycr.framework.context.enums.UserContextSource;
import com.ycr.framework.context.exception.ContextAuthException;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.resolver.ContextCredentialSkipPolicy;
import com.ycr.framework.context.resolver.UserContextResolveRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SaTokenUserContextResolverTest {

    private final SaTokenSessionManager sessionManager = mock(SaTokenSessionManager.class);

    private final SaTokenUserContextResolver resolver = new SaTokenUserContextResolver(
            sessionManager,
            new SaTokenConfig().setTokenName("Authorization").setTokenPrefix("Bearer"));

    @Test
    @DisplayName("有效BearerToken应恢复已验证身份与租户且忽略外部裸身份头")
    void bearerTokenShouldRestoreSessionContextAndIgnoreIdentityHeaders() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
        request.addHeader("Authorization", "Bearer token-1");
        request.addHeader("X-User-Id", "999");
        request.addHeader("X-Tenant-Id", "888");
        request.addHeader("X-Tenant-Code", "evil-tenant");
        UserContext expected = user(1001L, 10L, "tenant-a");
        when(sessionManager.findUserContext("token-1")).thenReturn(expected);

        UserContext actual = resolver.resolve(resolveRequest(request));

        assertSame(expected, actual);
        assertEquals(1001L, actual.getUserId());
        assertEquals(10L, actual.getTenantId());
        assertEquals("tenant-a", actual.getTenantCode());
        assertEquals(UserContextSource.TOKEN.name(), actual.getSource());
    }

    @Test
    @DisplayName("未提供凭据头时应返回null且不查询会话")
    void absentCredentialShouldReturnNullWithoutSessionLookup() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/status");

        assertTrue(resolver.supports(resolveRequest(request)));
        assertNull(resolver.resolve(resolveRequest(request)));
        verify(sessionManager, never()).findUserContext(any());
    }

    @Test
    @DisplayName("格式错误或空白凭据不得伪装为不适用必须明确抛出401认证异常")
    void malformedCredentialsShouldStaySupportedAndThrowContextAuthException() {
        for (String badHeader : new String[]{"", "   ", "Basic abc", "Bearer", "Bearer   "}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
            request.addHeader("Authorization", badHeader);

            assertTrue(resolver.supports(resolveRequest(request)));
            ContextAuthException ex = assertThrows(ContextAuthException.class,
                    () -> resolver.resolve(resolveRequest(request)));
            assertEquals(401, ex.getHttpStatus());
            assertEquals("AUTH_UNAUTHORIZED", ex.getCode());
        }
        verify(sessionManager, never()).findUserContext(any());
    }

    @Test
    @DisplayName("过期已撤销或版本失效的凭据必须明确抛出401认证异常")
    void expiredOrRevokedTokenShouldThrowContextAuthException() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
        request.addHeader("Authorization", "Bearer stale-token");
        when(sessionManager.findUserContext("stale-token")).thenReturn(null);

        ContextAuthException ex = assertThrows(ContextAuthException.class,
                () -> resolver.resolve(resolveRequest(request)));
        assertEquals(401, ex.getHttpStatus());
        assertEquals("AUTH_UNAUTHORIZED", ex.getCode());

        when(sessionManager.findUserContext("sa-expired"))
                .thenThrow(NotLoginException.newInstance("login", NotLoginException.TOKEN_TIMEOUT, "expired", "sa-expired"));
        MockHttpServletRequest expiredReq = new MockHttpServletRequest("GET", "/api/orders");
        expiredReq.addHeader("Authorization", "Bearer sa-expired");
        assertThrows(ContextAuthException.class, () -> resolver.resolve(resolveRequest(expiredReq)));
    }

    @Test
    @DisplayName("会话校验依赖不可用时不得降级为null或401必须透传依赖异常")
    void dependencyFailureShouldPropagateInsteadOfReturningNullOr401() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
        request.addHeader("Authorization", "Bearer valid-looking-token");
        IllegalStateException dependencyDown = new IllegalStateException("redis unreachable");
        when(sessionManager.findUserContext("valid-looking-token")).thenThrow(dependencyDown);

        IllegalStateException actual = assertThrows(IllegalStateException.class,
                () -> resolver.resolve(resolveRequest(request)));
        assertSame(dependencyDown, actual);
    }

    @Test
    @DisplayName("SaTokenException包装底层依赖异常时不得误判为401必须继续传播")
    void wrappedDependencyFailureInsideSaTokenExceptionShouldPropagateInsteadOf401() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/status");
        request.addHeader("Authorization", "Bearer valid-token");
        SaTokenException wrappedDependency = new SaTokenException("redis dao error",
                new RuntimeException("connection refused"));
        when(sessionManager.findUserContext("valid-token")).thenThrow(wrappedDependency);

        SaTokenException actual = assertThrows(SaTokenException.class,
                () -> resolver.resolve(resolveRequest(request)));
        assertSame(wrappedDependency, actual);

        // 纯 SaTokenException（无非 SaToken 底层故障根因）仍按 401 处理
        MockHttpServletRequest authFailReq = new MockHttpServletRequest("GET", "/api/status");
        authFailReq.addHeader("Authorization", "Bearer pure-sa-auth-error");
        when(sessionManager.findUserContext("pure-sa-auth-error"))
                .thenThrow(new SaTokenException("token invalid"));
        ContextAuthException authEx = assertThrows(ContextAuthException.class,
                () -> resolver.resolve(resolveRequest(authFailReq)));
        assertEquals(401, authEx.getHttpStatus());
    }

    @Test
    @DisplayName("仅精确匹配跳过策略的重新登录入口返回supports=false其余路径继续校验")
    void skipPolicyShouldOnlyExemptExactMatchedReloginEndpoint() {
        ContextCredentialSkipPolicy loginOnly = req ->
                "POST".equalsIgnoreCase(req.getMethod()) && "/api/admin/auth/login".equals(req.getRequestURI());
        SaTokenUserContextResolver policyResolver = new SaTokenUserContextResolver(
                sessionManager,
                new SaTokenConfig().setTokenName("Authorization").setTokenPrefix("Bearer"),
                List.of(loginOnly));

        assertFalse(policyResolver.supports(resolveRequest(new MockHttpServletRequest("POST", "/api/admin/auth/login"))));
        assertTrue(policyResolver.supports(resolveRequest(new MockHttpServletRequest("GET", "/api/admin/auth/login"))));
        assertTrue(policyResolver.supports(resolveRequest(new MockHttpServletRequest("POST", "/api/admin/auth/login/extra"))));
        assertTrue(policyResolver.supports(resolveRequest(new MockHttpServletRequest("GET", "/api/status"))));
    }

    private UserContextResolveRequest resolveRequest(MockHttpServletRequest request) {
        return new UserContextResolveRequest(request, "trace");
    }

    private UserContext user(Long userId, Long tenantId, String tenantCode) {
        UserContext userContext = new UserContext();
        userContext.setUserId(userId);
        userContext.setUsername("admin");
        userContext.setTenantId(tenantId);
        userContext.setTenantCode(tenantCode);
        return userContext;
    }
}
