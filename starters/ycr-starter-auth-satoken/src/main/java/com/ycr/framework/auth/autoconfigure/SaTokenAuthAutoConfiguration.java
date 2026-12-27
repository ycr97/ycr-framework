package com.ycr.framework.auth.autoconfigure;

import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.stp.StpLogic;
import cn.dev33.satoken.stp.StpUtil;
import com.ycr.framework.auth.handler.SaTokenExceptionHandler;
import com.ycr.framework.auth.resolver.SaTokenUserContextResolver;
import com.ycr.framework.auth.session.SaTokenSessionManager;
import com.ycr.framework.context.enums.UserContextSource;
import com.ycr.framework.context.resolver.ContextCredentialSkipPolicy;
import com.ycr.framework.security.web.SecuritySessionValidator;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

/**
 * Sa-Token 本地认证适配器核心自动配置。
 *
 * <p>通用方法授权切面与入口路由保护统一由 {@code ycr-starter-security} 提供，本配置不再重复注册
 * {@code AuthorizeAspect} 或 {@code SaInterceptor}，仅负责本地会话管理、Token 解析、Sa-Token 异常处理
 * 及对本地 {@code TOKEN} 身份的会话有效性校验。</p>
 *
 * @author ycr
 */
@AutoConfiguration
@ConditionalOnClass(StpUtil.class)
@ConditionalOnProperty(prefix = "ycr.auth.satoken", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(SaTokenAuthProperties.class)
public class SaTokenAuthAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public StpLogic saTokenStpLogic(SaTokenAuthProperties properties) {
        String authDomain = StringUtils.hasText(properties.getAuthDomain())
                ? properties.getAuthDomain().trim()
                : StpUtil.TYPE;
        return new StpLogic(authDomain);
    }

    @Bean
    @ConditionalOnMissingBean
    public SaTokenSessionManager saTokenSessionManager() {
        return new SaTokenSessionManager();
    }

    @Bean
    @ConditionalOnMissingBean
    public SaTokenExceptionHandler saTokenExceptionHandler() {
        return new SaTokenExceptionHandler();
    }

    @Bean
    @ConditionalOnMissingBean(SaTokenUserContextResolver.class)
    public SaTokenUserContextResolver saTokenUserContextResolver(
            SaTokenSessionManager sessionManager,
            SaTokenConfig saTokenConfig,
            ObjectProvider<ContextCredentialSkipPolicy> skipPolicies) {
        return new SaTokenUserContextResolver(sessionManager, saTokenConfig, skipPolicies.orderedStream().toList());
    }

    /**
     * 为 Security 统一入口拦截器挂载 Sa-Token 本地会话有效性校验（仅针对本地 TOKEN 来源身份，
     * 不影响纯下游受信身份）。
     */
    @Bean
    @ConditionalOnMissingBean(name = "saTokenSessionValidator")
    @ConditionalOnClass(SecuritySessionValidator.class)
    public SecuritySessionValidator saTokenSessionValidator() {
        return (userContext, request) -> {
            if (UserContextSource.TOKEN.name().equals(userContext.getSource())) {
                StpUtil.checkLogin();
            }
        };
    }

    @Bean
    InitializingBean saTokenOAuth2MutualExclusionValidator(Environment environment) {
        return () -> {
            if (environment.getProperty("ycr.auth.oauth2.resource-server.enabled", Boolean.class, false)) {
                throw new IllegalStateException(
                        "ycr.auth.satoken.enabled and ycr.auth.oauth2.resource-server.enabled cannot both be true");
            }
        };
    }
}
