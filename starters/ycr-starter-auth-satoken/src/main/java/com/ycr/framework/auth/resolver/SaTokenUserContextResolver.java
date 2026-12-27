package com.ycr.framework.auth.resolver;

import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.SaTokenException;
import com.ycr.framework.auth.session.SaTokenSessionManager;
import com.ycr.framework.context.enums.UserContextSource;
import com.ycr.framework.context.exception.ContextAuthException;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.resolver.ContextCredentialSkipPolicy;
import com.ycr.framework.context.resolver.UserContextResolveRequest;
import com.ycr.framework.context.resolver.UserContextResolver;
import org.springframework.core.Ordered;
import org.springframework.util.StringUtils;

import java.util.Enumeration;
import java.util.List;

/**
 * Sa-Token 用户上下文解析器（严格遵循身份解析三态契约）。
 *
 * <ul>
 *     <li>通过 {@link #supports(UserContextResolveRequest)} 判定当前入口是否参与本地 Token 解析（仅精确豁免的重新登录入口返回 {@code false}）；</li>
 *     <li>未提供凭据头时返回 {@code null}；</li>
 *     <li>提供有效凭据时返回已验证 {@link UserContext}；</li>
 *     <li>已提供凭据头但格式错误、前缀不匹配、空白、过期、已撤销或版本失效时抛出 {@link ContextAuthException}（401）；</li>
 *     <li>底层会话存储或数据库依赖不可用时，不吞掉也不转换为 401，继续向上传播依赖异常。</li>
 * </ul>
 *
 * @author ycr
 */
public class SaTokenUserContextResolver implements UserContextResolver {

    private final SaTokenSessionManager sessionManager;

    private final SaTokenConfig saTokenConfig;

    private final List<ContextCredentialSkipPolicy> skipPolicies;

    public SaTokenUserContextResolver(SaTokenSessionManager sessionManager, SaTokenConfig saTokenConfig) {
        this(sessionManager, saTokenConfig, List.of());
    }

    public SaTokenUserContextResolver(SaTokenSessionManager sessionManager,
                                      SaTokenConfig saTokenConfig,
                                      List<ContextCredentialSkipPolicy> skipPolicies) {
        this.sessionManager = sessionManager;
        this.saTokenConfig = saTokenConfig;
        this.skipPolicies = skipPolicies == null ? List.of() : List.copyOf(skipPolicies);
    }

    @Override
    public boolean supports(UserContextResolveRequest request) {
        if (request == null || request.getRequest() == null) {
            return false;
        }
        for (ContextCredentialSkipPolicy policy : skipPolicies) {
            if (policy.shouldSkip(request.getRequest())) {
                return false;
            }
        }
        return true;
    }

    @Override
    public UserContext resolve(UserContextResolveRequest request) {
        String tokenName = saTokenConfig.getTokenName();
        Enumeration<String> headerValues = request.getRequest().getHeaders(tokenName);
        if (headerValues == null || !headerValues.hasMoreElements()) {
            return null;
        }
        String rawValue = headerValues.nextElement();
        if (headerValues.hasMoreElements()) {
            throw new ContextAuthException("认证凭据头重复");
        }
        String token = extractAndValidateToken(rawValue);
        UserContext userContext;
        try {
            userContext = sessionManager.findUserContext(token);
        } catch (SaTokenException ex) {
            // 仅将明确的认证失效异常（NotLoginException 或无底层非 SaTokenException 根因的纯 SaTokenException）映射为 401；
            // 若 SaTokenException 包装了 Redis/数据库/IO 等底层依赖故障，禁止吞掉或误判为 401，继续向上传播。
            if (isAuthenticationFailure(ex)) {
                throw new ContextAuthException("认证凭据已失效或无效");
            }
            throw ex;
        }
        if (userContext == null) {
            throw new ContextAuthException("认证凭据已失效或无效");
        }
        userContext.setSource(UserContextSource.TOKEN.name());
        return userContext;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 150;
    }

    private boolean isAuthenticationFailure(SaTokenException ex) {
        if (ex instanceof NotLoginException) {
            return true;
        }
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            if (!(cause instanceof SaTokenException)) {
                return false;
            }
        }
        return true;
    }

    private String extractAndValidateToken(String rawValue) {
        if (!StringUtils.hasText(rawValue)) {
            throw new ContextAuthException("无效的认证凭据");
        }
        String tokenValue = rawValue.trim();
        String prefix = saTokenConfig.getTokenPrefix();
        if (!StringUtils.hasText(prefix)) {
            return tokenValue;
        }
        String expectedPrefix = prefix + " ";
        if (!tokenValue.regionMatches(true, 0, expectedPrefix, 0, expectedPrefix.length())) {
            throw new ContextAuthException("无效的认证凭据");
        }
        String valueWithoutPrefix = tokenValue.substring(expectedPrefix.length()).trim();
        if (!StringUtils.hasText(valueWithoutPrefix)) {
            throw new ContextAuthException("无效的认证凭据");
        }
        return valueWithoutPrefix;
    }
}
