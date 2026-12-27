package com.ycr.framework.context.servlet;

import com.ycr.framework.context.constant.ContextMdcConstants;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import org.slf4j.MDC;
import org.springframework.util.StringUtils;

/**
 * Servlet 请求中的 YCR 上下文绑定器。
 *
 * <p>严格只消费身份解析器已经验证产出的 {@link UserContext}，绝不直接读取客户端请求头构造用户、租户或权限身份。</p>
 *
 * @author ycr
 */
public class ServletContextBinder {

    /**
     * 清理旧上下文后绑定当前已验证用户上下文与对应租户上下文。
     */
    public void bind(UserContext userContext) {
        clear();
        if (userContext == null) {
            return;
        }
        UserContextHolder.set(userContext);
        restoreMdc(userContext);
        restoreTenantContext(userContext);
    }

    /**
     * 清理当前线程上的全部 YCR 请求身份与授权上下文（不清除外部 APM/Micrometer 设置的 traceId）。
     */
    public void clear() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
        MDC.remove(ContextMdcConstants.USER_ID);
        MDC.remove(ContextMdcConstants.TENANT_ID);
        MDC.remove(ContextMdcConstants.CLIENT_ID);
    }

    private void restoreMdc(UserContext userContext) {
        putMdc(ContextMdcConstants.USER_ID, userContext.getUserId());
        putMdc(ContextMdcConstants.TENANT_ID, userContext.getTenantId());
        putMdc(ContextMdcConstants.CLIENT_ID, userContext.getClientId());
    }

    private void putMdc(String key, Object value) {
        if (value != null) {
            MDC.put(key, String.valueOf(value));
        }
    }

    private void restoreTenantContext(UserContext userContext) {
        Long tenantId = userContext.getTenantId();
        String tenantCode = StringUtils.hasText(userContext.getTenantCode())
                ? userContext.getTenantCode().trim()
                : null;
        if (tenantId == null && tenantCode == null) {
            return;
        }
        TenantContext tenantContext = new TenantContext();
        tenantContext.setTenantId(tenantId);
        tenantContext.setTenantCode(tenantCode);
        TenantContextHolder.set(tenantContext);
    }
}
