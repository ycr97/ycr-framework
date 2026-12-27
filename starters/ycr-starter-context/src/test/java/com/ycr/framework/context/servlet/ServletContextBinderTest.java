package com.ycr.framework.context.servlet;

import com.ycr.framework.context.constant.ContextMdcConstants;
import com.ycr.framework.context.enums.UserContextSource;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ServletContextBinderTest {

    private final ServletContextBinder binder = new ServletContextBinder();

    @AfterEach
    void clearContext() {
        binder.clear();
        MDC.clear();
    }

    @Test
    @DisplayName("应仅消费已验证UserContext中的用户与租户信息并写入MDC")
    void bindsVerifiedUserAndTenantContext() {
        UserContext context = context(UserContextSource.TOKEN, 100L, 10L, "tenant-a", "web");

        binder.bind(context);

        assertEquals(context, UserContextHolder.get());
        assertEquals(10L, TenantContextHolder.getTenantId());
        assertEquals("tenant-a", TenantContextHolder.get().getTenantCode());
        assertEquals("100", MDC.get(ContextMdcConstants.USER_ID));
        assertEquals("10", MDC.get(ContextMdcConstants.TENANT_ID));
        assertEquals("web", MDC.get(ContextMdcConstants.CLIENT_ID));
    }

    @Test
    @DisplayName("重新绑定前应清理旧Holder授权操作与MDC且不破坏外部traceId")
    void clearsPreviousContextBeforeBindingAndPreservesTraceId() {
        UserContextHolder.set(context(UserContextSource.TOKEN, 1L, 1L, "old-tenant", "old"));
        MDC.put("traceId", "apm-trace-1");
        MDC.put(ContextMdcConstants.USER_ID, "1");
        MDC.put(ContextMdcConstants.TENANT_ID, "1");
        MDC.put(ContextMdcConstants.CLIENT_ID, "old");
        TenantContextHolder.set(new TenantContext());
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("old:op"));

        binder.bind(context(UserContextSource.TOKEN, 2L, null, null, "new"));

        assertEquals(2L, UserContextHolder.getUserId());
        assertNull(TenantContextHolder.get());
        assertNull(AuthorizedOperationContextHolder.current());
        assertEquals("2", MDC.get(ContextMdcConstants.USER_ID));
        assertNull(MDC.get(ContextMdcConstants.TENANT_ID));
        assertEquals("new", MDC.get(ContextMdcConstants.CLIENT_ID));
        assertEquals("apm-trace-1", MDC.get("traceId"));
    }

    private UserContext context(UserContextSource source, Long userId, Long tenantId,
                                String tenantCode, String clientId) {
        UserContext context = new UserContext();
        context.setSource(source.name());
        context.setUserId(userId);
        context.setTenantId(tenantId);
        context.setTenantCode(tenantCode);
        context.setClientId(clientId);
        return context;
    }
}
