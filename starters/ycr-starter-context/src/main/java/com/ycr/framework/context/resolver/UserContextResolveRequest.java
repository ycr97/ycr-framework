package com.ycr.framework.context.resolver;

import jakarta.servlet.http.HttpServletRequest;
import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 用户上下文解析请求。
 *
 * @author ycr
 */
@Data
@AllArgsConstructor
public class UserContextResolveRequest {

    private HttpServletRequest request;

    private String traceId;
}
