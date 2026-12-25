package com.ycr.framework.security.web;

import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.security.exception.AuthException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.List;

/**
 * 统一 Spring MVC 入口身份保护拦截器。
 *
 * <p>仅检查经可信解析链绑定的 {@link UserContextHolder#get()}，不读取客户端裸身份头；
 * 仅放行标准 CORS 预检请求（{@link CorsUtils#isPreFlightRequest(HttpServletRequest)}），
 * 不放行普通 {@code OPTIONS} 请求；若存在认证扩展注册的 {@link SecuritySessionValidator}，则继续执行会话有效性检查。</p>
 *
 * @author ycr
 */
public class SecurityAuthenticationInterceptor implements HandlerInterceptor, Ordered {

    /**
     * 默认拦截器顺序；应用级后续门禁（例如 Admin 强制改密拦截器）应注册在此顺序之后。
     */
    public static final int DEFAULT_ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    private final List<SecuritySessionValidator> sessionValidators;

    public SecurityAuthenticationInterceptor(List<SecuritySessionValidator> sessionValidators) {
        this.sessionValidators = sessionValidators == null ? List.of() : List.copyOf(sessionValidators);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (CorsUtils.isPreFlightRequest(request)) {
            return true;
        }
        UserContext userContext = UserContextHolder.get();
        if (userContext == null) {
            throw new AuthException();
        }
        for (SecuritySessionValidator validator : sessionValidators) {
            validator.validate(userContext, request);
        }
        return true;
    }

    @Override
    public int getOrder() {
        return DEFAULT_ORDER;
    }
}
