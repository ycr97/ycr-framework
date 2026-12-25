package com.ycr.framework.security.autoconfigure;

import com.ycr.framework.security.aspect.AuthorizeAspect;
import com.ycr.framework.security.web.SecurityAuthenticationInterceptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 统一路由入口保护自动配置测试（Level 2 显式开启）。
 */
class SecurityWebAutoConfigurationTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    SecurityAutoConfiguration.class,
                    SecurityWebAutoConfiguration.class));

    @Test
    @DisplayName("默认关闭路由保护时不装配拦截器")
    void shouldNotRegisterInterceptorWhenRouteProtectionDisabledByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(SecurityAuthenticationInterceptor.class);
            // 关闭路由保护不得意外关闭注解授权切面
            assertThat(context).hasSingleBean(AuthorizeAspect.class);
        });
    }

    @Test
    @DisplayName("显式开启路由保护时应装配统一入口拦截器")
    void shouldRegisterInterceptorWhenRouteProtectionExplicitlyEnabled() {
        runner.withPropertyValues("ycr.security.route-protection-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(SecurityAuthenticationInterceptor.class);
                    assertThat(context).hasSingleBean(AuthorizeAspect.class);
                });
    }

    @Test
    @DisplayName("自定义SecurityAuthenticationInterceptor应覆盖默认实现")
    void customInterceptorShouldBackOffDefault() {
        SecurityAuthenticationInterceptor custom = new SecurityAuthenticationInterceptor(List.of());
        runner.withPropertyValues("ycr.security.route-protection-enabled=true")
                .withBean(SecurityAuthenticationInterceptor.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasSingleBean(SecurityAuthenticationInterceptor.class);
                    assertThat(context.getBean(SecurityAuthenticationInterceptor.class)).isSameAs(custom);
                });
    }
}
