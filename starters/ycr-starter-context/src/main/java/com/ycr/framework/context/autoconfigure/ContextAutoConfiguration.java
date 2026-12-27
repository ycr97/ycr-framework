package com.ycr.framework.context.autoconfigure;

import com.ycr.framework.core.util.SpringContextHolder;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindResult;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.Locale;
import java.util.Map;

/**
 * 上下文模块自动配置。
 *
 * <p>提供与运行环境无关的 Spring 上下文持有器、上下文属性、退役云端信任配置校验与启动状态诊断。
 * Servlet 请求解析与 Filter 由 {@link ContextServletAutoConfiguration} 独立装配。</p>
 *
 * @author ycr
 */
@AutoConfiguration
@EnableConfigurationProperties(ContextProperties.class)
public class ContextAutoConfiguration {

    private static final String RETIRED_SECURITY_MODE_KEY = "ycr.context.security-mode";
    private static final String RETIRED_TRUST_HEADERS_KEY = "ycr.context.trust-headers";
    private static final String RETIRED_HEADER_SIGN_KEY = "ycr.context.header-sign";

    @Bean
    @ConditionalOnMissingBean
    public SpringContextHolder springContextHolder() {
        return new SpringContextHolder();
    }

    @Bean
    @ConditionalOnMissingBean
    public YcrStartupDiagnostics ycrStartupDiagnostics() {
        return new YcrStartupDiagnostics();
    }

    /**
     * 对已从 Framework 退役的云端身份模式与签名头配置执行快速失败，防止旧配置被静默降级为普通本地认证。
     */
    @Bean
    public InitializingBean contextLegacyConfigMigrationValidator(Environment environment) {
        return () -> {
            Binder binder = Binder.get(environment);
            BindResult<String> securityMode = binder.bind(RETIRED_SECURITY_MODE_KEY, String.class);
            if (securityMode.isBound()) {
                String raw = securityMode.orElse("");
                String normalized = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
                if ("gateway-trust".equals(normalized) || "gateway_trust".equals(normalized)
                        || "mixed".equals(normalized)) {
                    throw new IllegalStateException(
                            "Retired property '" + RETIRED_SECURITY_MODE_KEY + "=" + raw
                                    + "' is no longer supported in ycr-starter-context: internal gateway-trust/mixed "
                                    + "identity protocols have been moved out of ycr-framework and will not silently "
                                    + "fall back to local authentication. Migrate to ycr-cloud (ycr.cloud.*) or remove "
                                    + "this key for local-only applications.");
                }
                if ("token-verify".equals(normalized) || "token_verify".equals(normalized)) {
                    throw new IllegalStateException(
                            "Retired property '" + RETIRED_SECURITY_MODE_KEY + "=" + raw
                                    + "' has been removed from ycr-starter-context because local single-source "
                                    + "authentication is now the sole built-in mode. Remove '"
                                    + RETIRED_SECURITY_MODE_KEY + "' from your configuration.");
                }
                throw new IllegalStateException(
                        "Retired property '" + RETIRED_SECURITY_MODE_KEY
                                + "' is no longer supported in ycr-starter-context. Remove '"
                                + RETIRED_SECURITY_MODE_KEY + "' or migrate internal identity modes to ycr-cloud.");
            }
            if (binder.bind(RETIRED_TRUST_HEADERS_KEY, Boolean.class).isBound()) {
                throw new IllegalStateException(
                        "Retired property '" + RETIRED_TRUST_HEADERS_KEY
                                + "' is no longer supported in ycr-starter-context: trusted internal header "
                                + "protocols have been moved out of ycr-framework. Remove '"
                                + RETIRED_TRUST_HEADERS_KEY + "' or migrate to ycr-cloud.");
            }
            if (binder.bind(RETIRED_HEADER_SIGN_KEY, Bindable.mapOf(String.class, Object.class)).isBound()) {
                throw new IllegalStateException(
                        "Retired property prefix '" + RETIRED_HEADER_SIGN_KEY
                                + ".*' is no longer supported in ycr-starter-context: signed internal context "
                                + "headers have been moved out of ycr-framework. Remove '"
                                + RETIRED_HEADER_SIGN_KEY + ".*' or migrate to ycr-cloud.");
            }
        };
    }
}
