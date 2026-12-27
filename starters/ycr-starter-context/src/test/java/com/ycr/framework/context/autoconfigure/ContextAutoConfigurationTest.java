package com.ycr.framework.context.autoconfigure;

import com.ycr.framework.context.propagation.ContextTaskDecorator;
import com.ycr.framework.core.util.SpringContextHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 上下文基础自动配置测试。
 *
 * @author ycr
 */
class ContextAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ContextAutoConfiguration.class));

    @Test
    @DisplayName("应装配与运行环境无关的核心上下文基础Bean")
    void shouldRegisterCoreContextBeans() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(SpringContextHolder.class);
            assertThat(context).hasSingleBean(YcrStartupDiagnostics.class);
        });
    }

    @Test
    @DisplayName("缺少ServletApi时仍应保留通用上下文和线程传播能力")
    void shouldRetainNonServletCapabilitiesWhenServletApiMissing() {
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("jakarta.servlet"))
                .withConfiguration(AutoConfigurations.of(
                        ContextAutoConfiguration.class,
                        ContextTaskExecutionAutoConfiguration.class,
                        ContextServletAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(SpringContextHolder.class);
                    assertThat(context).hasSingleBean(ContextTaskDecorator.class);
                    assertThat(context).doesNotHaveBean("contextFilterRegistration");
                });
    }

    @Test
    @DisplayName("配置已退役的gateway-trust模式时必须启动失败并提示迁往Cloud")
    void shouldFailFastWhenRetiredGatewayTrustConfigured() {
        runner.withPropertyValues("ycr.context.security-mode=gateway-trust")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("ycr.context.security-mode")
                            .hasStackTraceContaining("ycr-cloud");
                });
    }

    @Test
    @DisplayName("配置已退役的mixed模式时必须启动失败并禁止静默降级为本地模式")
    void shouldFailFastWhenRetiredMixedConfigured() {
        runner.withPropertyValues("ycr.context.security-mode=mixed")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("ycr.context.security-mode")
                            .hasStackTraceContaining("ycr-cloud");
                });
    }

    @Test
    @DisplayName("配置已退役的token-verify模式时必须启动失败并提示移除旧键")
    void shouldFailFastWhenRetiredTokenVerifyConfigured() {
        runner.withPropertyValues("ycr.context.security-mode=token-verify")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("ycr.context.security-mode");
                });
    }

    @Test
    @DisplayName("配置已退役的trust-headers或header-sign时必须启动失败")
    void shouldFailFastWhenRetiredTrustHeadersOrHeaderSignConfigured() {
        runner.withPropertyValues("ycr.context.trust-headers=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("ycr.context.trust-headers");
                });

        runner.withPropertyValues("ycr.context.header-sign.secret=old-secret")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("ycr.context.header-sign");
                });
    }
}
