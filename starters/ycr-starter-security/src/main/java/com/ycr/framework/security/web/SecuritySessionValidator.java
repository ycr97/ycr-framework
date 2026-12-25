package com.ycr.framework.security.web;

import com.ycr.framework.context.model.UserContext;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 已解析身份的附加会话有效性校验扩展点。
 *
 * <p>由具体认证实现（例如 {@code ycr-starter-auth-satoken}）按需注册，
 * 以便在不使 {@code ycr-starter-security} 依赖 Sa-Token 的前提下保留本地会话有效性检查；
 * 纯下游受信身份场景无需注册实现即可正常通过入口保护。</p>
 *
 * @author ycr
 */
@FunctionalInterface
public interface SecuritySessionValidator {

    /**
     * 校验当前已绑定身份的会话有效性；失效时应抛出认证异常。
     */
    void validate(UserContext userContext, HttpServletRequest request);
}
