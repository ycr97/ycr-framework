package com.ycr.framework.context.filter;

import com.ycr.framework.context.exception.ContextAuthException;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.resolver.UserContextResolveRequest;
import com.ycr.framework.context.resolver.UserContextResolverChain;
import com.ycr.framework.context.servlet.ServletContextBinder;
import com.ycr.framework.trace.util.TraceUtils;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.util.StringUtils;

import java.io.IOException;

/**
 * 上下文过滤器。
 *
 * <p>职责有三：</p>
 * <ol>
 *     <li><b>还原</b>：入口先清理残留上下文，再通过 {@link UserContextResolverChain} 解析已验证身份并由 {@link ServletContextBinder} 绑定。</li>
 *     <li><b>失败处理</b>：当解析链抛出 {@link ContextAuthException} 时，直接在 Filter 层输出 401 统一错误响应并中止请求，
 *         绝不吞掉异常降级匿名执行；依赖故障异常（如 Redis/DB 不可用）继续向上传播由外层依赖错误处理器返回独立服务错误。</li>
 *     <li><b>清理</b>：请求结束（无论正常、认证失败还是异常）均在 finally 中清理上下文，避免线程池复用串号。</li>
 * </ol>
 *
 * @author ycr
 */
public class ContextFilter implements Filter {

    /**
     * 默认过滤器顺序常量；下游或应用自定义外层过滤器应基于此常量定位，禁止硬编码跨仓魔法数字。
     */
    public static final int DEFAULT_ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

    private final UserContextResolverChain resolverChain;

    private final ServletContextBinder contextBinder;

    private final ContextAuthFailureHandler failureHandler;

    private final ContextResolutionErrorHandler resolutionErrorHandler;

    public ContextFilter(UserContextResolverChain resolverChain) {
        this(resolverChain, new ServletContextBinder(), new DefaultContextAuthFailureHandler(), null);
    }

    public ContextFilter(UserContextResolverChain resolverChain,
                         ServletContextBinder contextBinder) {
        this(resolverChain, contextBinder, new DefaultContextAuthFailureHandler(), null);
    }

    public ContextFilter(UserContextResolverChain resolverChain,
                         ServletContextBinder contextBinder,
                         ContextAuthFailureHandler failureHandler) {
        this(resolverChain, contextBinder, failureHandler, null);
    }

    public ContextFilter(UserContextResolverChain resolverChain,
                         ServletContextBinder contextBinder,
                         ContextAuthFailureHandler failureHandler,
                         ContextResolutionErrorHandler resolutionErrorHandler) {
        this.resolverChain = resolverChain;
        this.contextBinder = contextBinder;
        this.failureHandler = failureHandler != null ? failureHandler : new DefaultContextAuthFailureHandler();
        this.resolutionErrorHandler = resolutionErrorHandler != null
                ? resolutionErrorHandler
                : (req, resp, ex) -> false;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        try {
            if (request instanceof HttpServletRequest httpRequest) {
                try {
                    restore(httpRequest);
                } catch (ContextAuthException ex) {
                    contextBinder.clear();
                    if (response instanceof HttpServletResponse httpResponse) {
                        failureHandler.handle(httpRequest, httpResponse, ex);
                        return;
                    }
                    throw ex;
                } catch (RuntimeException ex) {
                    // 仅对身份恢复阶段（restore）抛出的依赖故障调用专用处理器，绝不捕获下游 chain.doFilter 的业务异常；
                    // 清理上下文后再委派写出独立服务错误（如 503），避免残留半初始化状态或降级为匿名访问。
                    contextBinder.clear();
                    if (response instanceof HttpServletResponse httpResponse
                            && resolutionErrorHandler.handle(httpRequest, httpResponse, ex)) {
                        return;
                    }
                    throw ex;
                }
            }
            chain.doFilter(request, response);
        } finally {
            contextBinder.clear();
        }
    }

    private void restore(HttpServletRequest request) {
        contextBinder.clear();
        String traceId = TraceUtils.getTraceId();
        if (!StringUtils.hasText(traceId)) {
            traceId = request.getHeader(TraceUtils.HEADER_TRACE_ID);
        }
        UserContext userContext = resolverChain.resolve(new UserContextResolveRequest(request, traceId));
        if (userContext == null) {
            return;
        }
        contextBinder.bind(userContext);
    }
}
