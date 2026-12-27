package com.ycr.framework.context.resolver;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 身份凭据解析跳过策略扩展点。
 *
 * <p>仅用于业务应用精确声明极少数允许携带残留旧凭据进入的入口（例如 {@code POST /api/admin/auth/login}
 * 重新登录入口）。严禁按通用 {@code permit-paths} 或宽泛路径前缀跳过凭据校验。</p>
 *
 * @author ycr
 */
@FunctionalInterface
public interface ContextCredentialSkipPolicy {

    /**
     * 当前请求是否应跳过本地身份凭据解析。
     */
    boolean shouldSkip(HttpServletRequest request);
}
