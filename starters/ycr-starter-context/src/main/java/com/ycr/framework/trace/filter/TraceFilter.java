package com.ycr.framework.trace.filter;

import com.ycr.framework.trace.util.TraceUtils;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * 链路追踪过滤器
 *
 * <p>请求入口优先级：优先复用 MDC 中已有的 {@code traceId}（兼容企业 APM / Micrometer Tracing /
 * OpenTelemetry Agent），其次读取上游请求头，缺失时兜底生成并回写响应头；出口（finally）遵循
 * “谁设置谁清理”原则，避免覆盖外部链路上下文或造成线程池复用残留。</p>
 *
 * @author ycr
 */
public class TraceFilter implements Filter {

    private final String traceHeaderName;
    private final String requestHeaderName;

    public TraceFilter(String traceHeaderName, String requestHeaderName) {
        this.traceHeaderName = traceHeaderName;
        this.requestHeaderName = requestHeaderName;
    }

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) servletRequest;
        HttpServletResponse response = (HttpServletResponse) servletResponse;

        String existingTraceId = TraceUtils.getTraceId();
        boolean ownedTraceId = existingTraceId == null || existingTraceId.isBlank();
        String traceId = existingTraceId;
        if (ownedTraceId) {
            traceId = request.getHeader(traceHeaderName);
            if (traceId == null || traceId.isBlank()) {
                traceId = TraceUtils.generateTraceId();
            }
            TraceUtils.setTraceId(traceId);
        }

        String existingRequestId = TraceUtils.getRequestId();
        boolean ownedRequestId = existingRequestId == null || existingRequestId.isBlank();
        String requestId = existingRequestId;
        if (ownedRequestId) {
            requestId = request.getHeader(requestHeaderName);
            if (requestId == null || requestId.isBlank()) {
                requestId = TraceUtils.generateTraceId();
            }
            TraceUtils.setRequestId(requestId);
        }

        response.setHeader(traceHeaderName, traceId);
        response.setHeader(requestHeaderName, requestId);

        try {
            chain.doFilter(request, response);
        } finally {
            if (ownedRequestId) {
                TraceUtils.removeRequestId();
            }
            if (ownedTraceId) {
                TraceUtils.removeTraceId();
            }
        }
    }
}
