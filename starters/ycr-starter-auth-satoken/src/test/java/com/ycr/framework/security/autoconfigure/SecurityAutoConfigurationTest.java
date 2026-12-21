package com.ycr.framework.security.autoconfigure;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 安全模块自动配置测试（Level 1 注解触发默认开启，支持显式关闭）
 */
class SecurityAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SecurityAutoConfiguration.class));

    @Test
    @DisplayName("默认应注册权限校验器与注解鉴权切面")
    void shouldRegisterPermissionCheckerAndAuthorizeAspectByDefault() {
        runner.run(context -> {
            assertThat(context).hasBean("authorizeAspect");
            assertThat(context).hasBean("permissionChecker");
        });
    }

    @Test
    @DisplayName("显式关闭时不应注册鉴权切面")
    void shouldNotRegisterAuthorizeAspectWhenDisabled() {
        runner.withPropertyValues("ycr.security.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean("authorizeAspect");
                    assertThat(context).hasBean("permissionChecker");
                });
    }
}
