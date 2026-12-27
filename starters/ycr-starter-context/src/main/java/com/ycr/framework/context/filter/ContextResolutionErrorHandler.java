package com.ycr.framework.context.filter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * Servlet Filter 身份恢复阶段的依赖异常处理器扩展点。
 *
 * <p>仅在 {@link ContextFilter} 执行身份恢复（{@code restore}）期间捕获到非认证业务异常
 * （如会话存储 Redis 或账号库不可用）时触发，不会拦截下游业务 {@code FilterChain.doFilter} 抛出的异常，
 * 从而既保证公开接口携带凭据时的认证依赖故障可统一映射为 503，又避免误伤下游公开接口自身的业务异常。</p>
 *
 * @author ycr
 */
@FunctionalInterface
public interface ContextResolutionErrorHandler {

    /**
     * 尝试处理身份恢复阶段抛出的非认证依赖异常。
     *
     * @param request   当前 HTTP 请求
     * @param response  当前 HTTP 响应
     * @param exception 身份恢复阶段抛出的运行时异常
     * @return {@code true} 表示已写出错误响应并中止请求；{@code false} 表示未处理，由过滤器继续向外抛出
     * @throws IOException 写出响应失败时抛出
     */
    boolean handle(HttpServletRequest request, HttpServletResponse response, RuntimeException exception)
            throws IOException;
}
