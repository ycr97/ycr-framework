package com.ycr.framework.rpc.interceptor;

import com.ycr.framework.context.autoconfigure.ContextProperties;
import com.ycr.framework.context.constant.ContextHeaderConstants;
import com.ycr.framework.context.holder.AppContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AppContext;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.sign.ContextHeaderSigner;
import com.ycr.framework.context.sign.ContextHeaderSnapshot;
import com.ycr.framework.context.util.ContextValueUtils;
import com.ycr.framework.rpc.autoconfigure.RpcProperties;
import com.ycr.framework.trace.util.TraceUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.util.Collection;
import java.util.Objects;
import java.util.UUID;

/**
 * RestClient / @HttpExchange 微服务零信任安全拦截器。
 *
 * <p>核心保障：</p>
 * <ul>
 *     <li>严格按 {@code ycr.rpc.internal-clients} 白名单隔离，绝不向第三方外部服务泄露内部身份头或 Token；</li>
 *     <li>对白名单内服务透传用户/租户/应用上下文，并以目标服务名作为 {@code audience} 计算 HMAC-SHA256 签名与 Nonce；</li>
 *     <li>跨服务透传 {@code X-Trace-Id} 与语言头，与下游 {@code ContextFilter}/{@code SignedHeaderUserContextResolver} 闭环。</li>
 * </ul>
 *
 * @author ycr
 */
public class RpcContextRequestInterceptor implements ClientHttpRequestInterceptor {

    private final String targetService;
    private final RpcProperties rpcProperties;
    private final ContextProperties contextProperties;
    private final ContextHeaderSigner signer;

    public RpcContextRequestInterceptor(String targetService,
                                        RpcProperties rpcProperties,
                                        ContextProperties contextProperties,
                                        ContextHeaderSigner signer) {
        this.targetService = Objects.requireNonNull(targetService, "targetService 不能为空");
        this.rpcProperties = Objects.requireNonNull(rpcProperties, "rpcProperties 不能为空");
        this.contextProperties = Objects.requireNonNull(contextProperties, "contextProperties 不能为空");
        this.signer = Objects.requireNonNull(signer, "signer 不能为空");
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        HttpHeaders headers = request.getHeaders();
        applyTraceAndLocale(headers);

        if (rpcProperties.isInternalClient(targetService)) {
            if (rpcProperties.isTokenPassEnabled()) {
                passAuthorizationHeader(headers);
            }
            if (rpcProperties.isContextPassEnabled()) {
                applyIdentityHeaders(headers);
                signContextHeaders(request, headers);
            }
        }
        return execution.execute(request, body);
    }

    private void applyTraceAndLocale(HttpHeaders headers) {
        String traceId = TraceUtils.getTraceId();
        if (traceId != null && !traceId.isBlank() && !headers.containsHeader(TraceUtils.HEADER_TRACE_ID)) {
            headers.set(TraceUtils.HEADER_TRACE_ID, traceId);
        }
        if (rpcProperties.isLocalePassEnabled()) {
            HttpServletRequest current = currentRequest();
            if (current != null) {
                String lang = current.getHeader(rpcProperties.getLanguageHeader());
                if (lang != null && !lang.isBlank() && !headers.containsHeader(rpcProperties.getLanguageHeader())) {
                    headers.set(rpcProperties.getLanguageHeader(), lang);
                }
            }
        }
    }

    private void passAuthorizationHeader(HttpHeaders headers) {
        HttpServletRequest current = currentRequest();
        if (current != null && !headers.containsHeader(HttpHeaders.AUTHORIZATION)) {
            String auth = current.getHeader(HttpHeaders.AUTHORIZATION);
            if (auth != null && !auth.isBlank()) {
                headers.set(HttpHeaders.AUTHORIZATION, auth);
            }
        }
    }

    private void applyIdentityHeaders(HttpHeaders headers) {
        UserContext user = UserContextHolder.get();
        if (user != null) {
            setIfPresent(headers, ContextHeaderConstants.HEADER_USER_ID,
                    user.getUserId() == null ? null : String.valueOf(user.getUserId()));
            setIfPresent(headers, ContextHeaderConstants.HEADER_USERNAME, user.getUsername());
            setIfPresent(headers, ContextHeaderConstants.HEADER_NICKNAME, user.getNickname());
            setIfPresent(headers, ContextHeaderConstants.HEADER_DEPT_ID,
                    user.getDeptId() == null ? null : String.valueOf(user.getDeptId()));
            setIfPresent(headers, ContextHeaderConstants.HEADER_TENANT_ID,
                    user.getTenantId() == null ? null : String.valueOf(user.getTenantId()));
            writeCollection(headers, ContextHeaderConstants.HEADER_ROLES, user.getRoles());
            writeCollection(headers, ContextHeaderConstants.HEADER_PERMISSIONS, user.getPermissions());
            setIfPresent(headers, ContextHeaderConstants.HEADER_CLIENT_ID, user.getClientId());
            setIfPresent(headers, ContextHeaderConstants.HEADER_USER_SOURCE, user.getSource());
        }

        TenantContext tenant = TenantContextHolder.get();
        if (tenant != null) {
            if (tenant.getTenantId() != null && !headers.containsHeader(ContextHeaderConstants.HEADER_TENANT_ID)) {
                headers.set(ContextHeaderConstants.HEADER_TENANT_ID, String.valueOf(tenant.getTenantId()));
            }
            setIfPresent(headers, ContextHeaderConstants.HEADER_TENANT_CODE, tenant.getTenantCode());
        }

        AppContext app = AppContextHolder.get();
        if (app != null) {
            setIfPresent(headers, ContextHeaderConstants.HEADER_APP_ID, app.getAppId());
        }
    }

    private void signContextHeaders(HttpRequest request, HttpHeaders headers) {
        if (!contextProperties.getHeaderSign().isEnabled() || !hasIdentityHeader(headers)) {
            return;
        }
        if (targetService.isBlank()) {
            throw new IllegalStateException("上下文透传必须关联明确的下游目标服务名 (audience)");
        }
        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString();
        headers.set(contextProperties.getHeaderSign().getTimestampHeader(), timestamp);
        headers.set(contextProperties.getHeaderSign().getNonceHeader(), nonce);
        headers.set(ContextHeaderConstants.HEADER_CONTEXT_AUDIENCE, targetService);

        ContextHeaderSnapshot snapshot = new ContextHeaderSnapshot();
        snapshot.setMethod(request.getMethod().name());
        snapshot.setPath(request.getURI().getRawPath());
        snapshot.setAudience(targetService);
        snapshot.setTimestamp(timestamp);
        snapshot.setNonce(nonce);
        snapshot.setUserId(headers.getFirst(ContextHeaderConstants.HEADER_USER_ID));
        snapshot.setUsername(headers.getFirst(ContextHeaderConstants.HEADER_USERNAME));
        snapshot.setNickname(headers.getFirst(ContextHeaderConstants.HEADER_NICKNAME));
        snapshot.setTenantId(headers.getFirst(ContextHeaderConstants.HEADER_TENANT_ID));
        snapshot.setTenantCode(headers.getFirst(ContextHeaderConstants.HEADER_TENANT_CODE));
        snapshot.setDeptId(headers.getFirst(ContextHeaderConstants.HEADER_DEPT_ID));
        snapshot.setRoles(headers.getFirst(ContextHeaderConstants.HEADER_ROLES));
        snapshot.setPermissions(headers.getFirst(ContextHeaderConstants.HEADER_PERMISSIONS));
        snapshot.setClientId(headers.getFirst(ContextHeaderConstants.HEADER_CLIENT_ID));
        snapshot.setAppId(headers.getFirst(ContextHeaderConstants.HEADER_APP_ID));
        snapshot.setTraceId(headers.getFirst(TraceUtils.HEADER_TRACE_ID));

        headers.set(contextProperties.getHeaderSign().getSignatureHeader(),
                signer.sign(snapshot, contextProperties.getHeaderSign().getSecret()));
    }

    private boolean hasIdentityHeader(HttpHeaders headers) {
        return headers.containsHeader(ContextHeaderConstants.HEADER_USER_ID)
                || headers.containsHeader(ContextHeaderConstants.HEADER_USERNAME)
                || headers.containsHeader(ContextHeaderConstants.HEADER_TENANT_ID)
                || headers.containsHeader(ContextHeaderConstants.HEADER_ROLES)
                || headers.containsHeader(ContextHeaderConstants.HEADER_PERMISSIONS);
    }

    private void writeCollection(HttpHeaders headers, String headerName, Collection<String> values) {
        String joined = ContextValueUtils.joinCommaSeparated(values);
        if (!joined.isEmpty()) {
            headers.set(headerName, joined);
        }
    }

    private void setIfPresent(HttpHeaders headers, String name, String value) {
        if (value != null && !value.isBlank()) {
            headers.set(name, value);
        }
    }

    private HttpServletRequest currentRequest() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                return attrs.getRequest();
            }
        } catch (NoClassDefFoundError ignored) {
            // 非 Web 环境忽略
        }
        return null;
    }
}
