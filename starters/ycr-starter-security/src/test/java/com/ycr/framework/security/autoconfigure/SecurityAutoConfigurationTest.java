package com.ycr.framework.security.autoconfigure;

import com.ycr.framework.security.aspect.AuthorizeAspect;
import com.ycr.framework.security.checker.ContextPermissionChecker;
import com.ycr.framework.security.checker.PermissionChecker;
import com.ycr.framework.security.web.SecurityExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 独立安全模块自动配置测试（Level 1 注解触发默认开启，支持显式关闭与旧配置迁移强检）。
 */
class SecurityAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SecurityAutoConfiguration.class));

    @Test
    @DisplayName("默认应注册权限校验器与注解鉴权切面")
    void shouldRegisterPermissionCheckerAndAuthorizeAspectByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PermissionChecker.class);
            assertThat(context.getBean(PermissionChecker.class)).isInstanceOf(ContextPermissionChecker.class);
            assertThat(context).hasSingleBean(AuthorizeAspect.class);
        });
    }

    @Test
    @DisplayName("显式关闭时不应注册鉴权切面但保留权限校验器")
    void shouldNotRegisterAuthorizeAspectWhenDisabled() {
        runner.withPropertyValues("ycr.security.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(AuthorizeAspect.class);
                    assertThat(context).hasSingleBean(PermissionChecker.class);
                });
    }

    @Test
    @DisplayName("自定义PermissionChecker应覆盖默认实现")
    void customPermissionCheckerShouldBackOffDefault() {
        PermissionChecker custom = mock(PermissionChecker.class);
        runner.withBean(PermissionChecker.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasSingleBean(PermissionChecker.class);
                    assertThat(context.getBean(PermissionChecker.class)).isSameAs(custom);
                });
    }

    @Test
    @DisplayName("缺失SaToken和Redis与Web类路径时纯Security仍应正常装配")
    void pureSecurityShouldWorkWithoutSaTokenRedisOrWebClasspath() {
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(
                        "cn.dev33.satoken",
                        "org.redisson",
                        "com.baomidou",
                        "org.springframework.web"))
                .withConfiguration(AutoConfigurations.of(SecurityAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(PermissionChecker.class);
                    assertThat(context).hasSingleBean(AuthorizeAspect.class);
                });
    }

    @Test
    @DisplayName("仅配置旧ycr.auth.satoken.permit-paths时应快速失败并给出迁移提示")
    void legacyPermitPathsShouldFailFastWithMigrationHint() {
        runner.withPropertyValues("ycr.auth.satoken.permit-paths[0]=/public")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.auth.satoken.permit-paths")
                            .hasMessageContaining("ycr.security.permit-paths");
                });
    }

    @Test
    @DisplayName("同时配置新旧permit-paths时应明确冲突失败且不合并白名单")
    void conflictingOldAndNewPermitPathsShouldFailFast() {
        runner.withPropertyValues(
                        "ycr.auth.satoken.permit-paths[0]=/legacy",
                        "ycr.security.permit-paths[0]=/public")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("Conflicting permit-paths")
                            .hasMessageContaining("never merged");
                });
    }

    @Test
    @DisplayName("配置旧ycr.auth.satoken.endpoint-policy时应快速失败并给出迁移提示")
    void legacyEndpointPolicyShouldFailFastWithMigrationHint() {
        runner.withPropertyValues("ycr.auth.satoken.endpoint-policy=authenticated")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.auth.satoken.endpoint-policy")
                            .hasMessageContaining("ycr.security.route-protection-enabled");
                });
    }

    @Test
    @DisplayName("缺失spring-webmvc依赖但显式开启路由保护时应快速失败")
    void routeProtectionEnabledWithoutWebMvcDependencyShouldFailFast() {
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("org.springframework.web.servlet"))
                .withConfiguration(AutoConfigurations.of(SecurityAutoConfiguration.class))
                .withPropertyValues("ycr.security.route-protection-enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.security.route-protection-enabled=true")
                            .hasMessageContaining("spring-webmvc");
                });
    }

    @Test
    @DisplayName("具备spring-webmvc依赖但以非WebCLI模式启动时路由保护应安全退避")
    void routeProtectionInNonWebCliModeWithWebMvcPresentShouldBackOffCleanly() {
        runner.withConfiguration(AutoConfigurations.of(SecurityWebAutoConfiguration.class))
                .withPropertyValues("ycr.security.route-protection-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AuthorizeAspect.class);
                });
    }

    @Test
    @DisplayName("Servlet Web环境缺少GlobalExceptionHandler时应注册兜底SecurityExceptionHandler")
    void servletWebWithoutGlobalExceptionHandlerShouldRegisterSecurityExceptionHandler() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SecurityAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(SecurityExceptionHandler.class);
                });
    }

    @Test
    @DisplayName("配置已退役的REMOTE权限模式时应快速失败并提示迁移方向")
    void retiredRemotePermissionModeShouldFailFast() {
        runner.withPropertyValues("ycr.security.permission.mode=REMOTE")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.security.permission.mode")
                            .hasMessageContaining("REMOTE")
                            .hasMessageContaining("PermissionChecker");
                });
    }

    @Test
    @DisplayName("配置已退役的MIXED权限模式（不区分大小写）时应快速失败")
    void retiredMixedPermissionModeCaseInsensitiveShouldFailFast() {
        runner.withPropertyValues("ycr.security.permission.mode=mixed")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.security.permission.mode")
                            .hasMessageContaining("MIXED")
                            .hasMessageContaining("PermissionChecker");
                });
    }

    @Test
    @DisplayName("显式配置已退役的CONTEXT权限模式时应统一拒绝并提示移除旧键")
    void retiredContextPermissionModeShouldFailFastWithRemovalHint() {
        runner.withPropertyValues("ycr.security.permission.mode=CONTEXT")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.security.permission.mode")
                            .hasMessageContaining("ContextPermissionChecker");
                });
    }

    @Test
    @DisplayName("配置未知旧权限模式时应快速失败且不回显任意原始值")
    void unknownLegacyPermissionModeShouldFailFast() {
        runner.withPropertyValues("ycr.security.permission.mode=CUSTOM_SECRET_MODE")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.security.permission.mode")
                            .hasMessageContaining("PermissionChecker")
                            .hasMessageNotContaining("CUSTOM_SECRET_MODE");
                });
    }

    @Test
    @DisplayName("配置非空sensitive-permissions（列表与逗号分隔形式）时应快速失败且不泄漏权限内容")
    void retiredSensitivePermissionsShouldFailFastWithoutLeakingValues() {
        runner.withPropertyValues("ycr.security.permission.sensitive-permissions[0]=payment:refund")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.security.permission.sensitive-permissions")
                            .hasMessageContaining("PermissionChecker")
                            .hasMessageNotContaining("payment:refund");
                });

        runner.withPropertyValues("ycr.security.permission.sensitive-permissions=payment:refund,order:delete")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.security.permission.sensitive-permissions")
                            .hasMessageContaining("PermissionChecker")
                            .hasMessageNotContaining("payment:refund")
                            .hasMessageNotContaining("order:delete");
                });
    }

    @Test
    @DisplayName("自定义PermissionChecker存在时不得静默绕过已退役远程权限配置校验")
    void customPermissionCheckerMustNotBypassRetiredRemoteConfigValidation() {
        PermissionChecker custom = mock(PermissionChecker.class);
        runner.withBean(PermissionChecker.class, () -> custom)
                .withPropertyValues(
                        "ycr.security.permission.mode=REMOTE",
                        "ycr.security.permission.sensitive-permissions[0]=payment:refund")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("ycr.security.permission.mode");
                });
    }
}
