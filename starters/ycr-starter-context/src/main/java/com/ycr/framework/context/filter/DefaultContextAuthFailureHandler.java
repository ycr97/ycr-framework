package com.ycr.framework.context.filter;

import com.ycr.framework.context.exception.ContextAuthException;
import com.ycr.framework.core.model.R;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 默认 Filter 阶段认证失败处理器：以与 {@link R} 一致的 JSON 契约直接响应 401，
 * 不依赖 Jackson 或 MVC 异常处理链路，且不泄露原始 Token、敏感请求头或内部异常堆栈。
 *
 * @author ycr
 */
@Slf4j
public class DefaultContextAuthFailureHandler implements ContextAuthFailureHandler {

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, ContextAuthException exception)
            throws IOException {
        log.warn("Filter 阶段认证失败: method={} uri={} code={} message={}",
                request.getMethod(), request.getRequestURI(), exception.getCode(), exception.getMessage());
        if (response.isCommitted()) {
            return;
        }
        R<Void> body = R.fail(exception.getCode(), exception.getMessage());
        response.setStatus(exception.getHttpStatus());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(toJson(body));
        response.getWriter().flush();
    }

    private String toJson(R<Void> body) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"code\":");
        appendJsonString(sb, body.getCode());
        sb.append(",\"msg\":");
        appendJsonString(sb, body.getMsg());
        sb.append(",\"success\":").append(body.isSuccess());
        sb.append(",\"timestamp\":").append(body.getTimestamp());
        sb.append(",\"data\":null}");
        return sb.toString();
    }

    private void appendJsonString(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
