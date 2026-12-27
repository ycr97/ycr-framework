package com.ycr.framework.context.filter;

import com.ycr.framework.context.exception.ContextAuthException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * Servlet Filter 阶段认证失败处理器。
 *
 * <p>在请求进入 MVC DispatcherServlet 之前即可向客户端输出统一的错误响应，
 * 避免依赖仅在进入 Controller 后才生效的 {@code @RestControllerAdvice}。</p>
 *
 * @author ycr
 */
@FunctionalInterface
public interface ContextAuthFailureHandler {

    /**
     * 处理 Filter 阶段的上下文认证异常。
     */
    void handle(HttpServletRequest request, HttpServletResponse response, ContextAuthException exception)
            throws IOException;
}
