package com.ycr.framework.security.autoconfigure;

import com.ycr.framework.security.aspect.AuthorizeAspect;
import com.ycr.framework.security.checker.ContextPermissionChecker;
import com.ycr.framework.security.checker.PermissionChecker;
import com.ycr.framework.security.properties.SecurityProperties;
import com.ycr.framework.security.web.SecurityExceptionHandler;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindResult;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Locale;

/**
 * 独立安全授权模块核心自动配置。
 *
 * <p>提供默认本地 {@link ContextPermissionChecker} 与唯一 {@link AuthorizeAspect}（Level 1 默认就绪，
 * 可通过 {@code ycr.security.enabled=false} 关闭），并对已迁移或已退役的旧配置键执行快速失败提示。</p>
 *
 * @author ycr
 */
@AutoConfiguration
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityAutoConfiguration {

    private static final String LEGACY_PERMIT_PATHS_KEY = "ycr.auth.satoken.permit-paths";
    private static final String LEGACY_ENDPOINT_POLICY_KEY = "ycr.auth.satoken.endpoint-policy";
    private static final String LEGACY_PERMISSION_MODE_KEY = "ycr.security.permission.mode";
    private static final String LEGACY_SENSITIVE_PERMISSIONS_KEY = "ycr.security.permission.sensitive-permissions";
    private static final String SECURITY_PERMIT_PATHS_KEY = "ycr.security.permit-paths";

    /**
     * 注册默认本地权限校验器（业务自定义 {@link PermissionChecker} 时自动退让）。
     */
    @Bean
    @ConditionalOnMissingBean(PermissionChecker.class)
    public PermissionChecker permissionChecker() {
        return new ContextPermissionChecker();
    }

    /**
     * 注册唯一的 YCR 方法授权切面（Level 1 注解触发能力，默认开启；可通过 {@code ycr.security.enabled=false} 关闭）。
     */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ycr.security", name = "enabled", havingValue = "true", matchIfMissing = true)
    public AuthorizeAspect authorizeAspect(ObjectProvider<PermissionChecker> permissionCheckerProvider) {
        return new AuthorizeAspect(permissionCheckerProvider::getObject);
    }

    /**
     * 校验已迁出的旧白名单、旧端点策略与已退役的远程权限模式配置，防止静默退化或新旧白名单合并。
     */
    @Bean
    public InitializingBean securityLegacyConfigMigrationValidator(Environment environment) {
        return () -> {
            Binder binder = Binder.get(environment);
            boolean hasLegacyPermitPaths = binder.bind(LEGACY_PERMIT_PATHS_KEY, Bindable.listOf(String.class)).isBound();
            boolean hasNewPermitPaths = binder.bind(SECURITY_PERMIT_PATHS_KEY, Bindable.listOf(String.class)).isBound();
            if (hasLegacyPermitPaths && hasNewPermitPaths) {
                throw new IllegalStateException(
                        "Conflicting permit-paths configuration: both '" + LEGACY_PERMIT_PATHS_KEY
                                + "' and '" + SECURITY_PERMIT_PATHS_KEY
                                + "' are configured. Remove '" + LEGACY_PERMIT_PATHS_KEY
                                + "' and keep only '" + SECURITY_PERMIT_PATHS_KEY
                                + "' (legacy and new allowlists are never merged).");
            }
            if (hasLegacyPermitPaths) {
                throw new IllegalStateException(
                        "Legacy property '" + LEGACY_PERMIT_PATHS_KEY
                                + "' has been migrated to '" + SECURITY_PERMIT_PATHS_KEY
                                + "'. Move public paths to '" + SECURITY_PERMIT_PATHS_KEY
                                + "' and explicitly set 'ycr.security.route-protection-enabled=true' when global route protection is required.");
            }
            if (binder.bind(LEGACY_ENDPOINT_POLICY_KEY, String.class).isBound()) {
                throw new IllegalStateException(
                        "Legacy property '" + LEGACY_ENDPOINT_POLICY_KEY
                                + "' has been replaced by 'ycr.security.route-protection-enabled'. "
                                + "Set 'ycr.security.route-protection-enabled=true' for global route protection "
                                + "or omit/set false for annotation-only protection.");
            }
            validateRetiredPermissionConfig(binder);
        };
    }

    private void validateRetiredPermissionConfig(Binder binder) {
        BindResult<String> legacyPermissionMode = binder.bind(LEGACY_PERMISSION_MODE_KEY, String.class);
        if (legacyPermissionMode.isBound()) {
            String rawMode = legacyPermissionMode.orElse("");
            String normalizedMode = rawMode == null ? "" : rawMode.trim().toUpperCase(Locale.ROOT);
            if ("CONTEXT".equals(normalizedMode)) {
                throw new IllegalStateException(
                        "Retired property '" + LEGACY_PERMISSION_MODE_KEY
                                + "' is no longer supported because local ContextPermissionChecker is now the sole built-in mode. "
                                + "Remove '" + LEGACY_PERMISSION_MODE_KEY + "' from your configuration.");
            }
            if ("REMOTE".equals(normalizedMode) || "MIXED".equals(normalizedMode)) {
                throw new IllegalStateException(
                        "Retired property '" + LEGACY_PERMISSION_MODE_KEY + "=" + normalizedMode
                                + "' is no longer supported: remote/mixed permission modes have been retired from ycr-starter-security "
                                + "and will not silently fall back to local ContextPermissionChecker. "
                                + "Remove '" + LEGACY_PERMISSION_MODE_KEY
                                + "' and register a custom PermissionChecker SPI bean if remote authorization is required.");
            }
            throw new IllegalStateException(
                    "Retired property '" + LEGACY_PERMISSION_MODE_KEY
                            + "' has an unsupported value and is no longer supported in ycr-starter-security. "
                            + "Remove '" + LEGACY_PERMISSION_MODE_KEY
                            + "' and register a custom PermissionChecker SPI bean if custom authorization is required.");
        }
        BindResult<List<String>> legacySensitivePermissions =
                binder.bind(LEGACY_SENSITIVE_PERMISSIONS_KEY, Bindable.listOf(String.class));
        if (legacySensitivePermissions.isBound()
                && legacySensitivePermissions.get().stream().anyMatch(StringUtils::hasText)) {
            throw new IllegalStateException(
                    "Retired property '" + LEGACY_SENSITIVE_PERMISSIONS_KEY
                            + "' is no longer supported: remote/mixed sensitive-permission routing has been retired from ycr-starter-security "
                            + "and will not silently fall back to local ContextPermissionChecker. "
                            + "Remove '" + LEGACY_SENSITIVE_PERMISSIONS_KEY
                            + "' and register a custom PermissionChecker SPI bean if sensitive permissions require remote verification.");
        }
    }

    /**
     * 显式开启全局路由保护但缺少 spring-webmvc 依赖时快速失败；
     * 依赖齐全但应用以非 Web CLI 模式（如 bootstrap-init）运行时，由 SecurityWebAutoConfiguration 按 Servlet 条件自然退避。
     */
    @Bean
    @ConditionalOnProperty(prefix = "ycr.security", name = "route-protection-enabled", havingValue = "true")
    public InitializingBean securityRouteProtectionDependencyValidator(ApplicationContext applicationContext) {
        return () -> {
            ClassLoader classLoader = applicationContext.getClassLoader();
            boolean hasWebMvc = ClassUtils.isPresent("org.springframework.web.servlet.HandlerInterceptor", classLoader)
                    && ClassUtils.isPresent("org.springframework.web.servlet.config.annotation.WebMvcConfigurer", classLoader);
            if (!hasWebMvc) {
                throw new IllegalStateException(
                        "ycr.security.route-protection-enabled=true requires spring-webmvc on the classpath");
            }
        };
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass(name = "org.springframework.web.bind.annotation.RestControllerAdvice")
    static class SecurityWebExceptionHandlerConfiguration {

        @Bean
        @ConditionalOnMissingBean(type = "com.ycr.framework.web.handler.GlobalExceptionHandler")
        public SecurityExceptionHandler securityExceptionHandler() {
            return new SecurityExceptionHandler();
        }
    }
}
