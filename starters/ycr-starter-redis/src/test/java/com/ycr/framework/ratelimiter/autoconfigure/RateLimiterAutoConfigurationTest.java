package com.ycr.framework.ratelimiter.autoconfigure;

import com.ycr.framework.idempotent.autoconfigure.IdempotentAutoConfiguration;
import com.ycr.framework.ratelimiter.aop.RateLimiterAspect;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * RateLimiterAutoConfiguration 装配与开关测试
 *
 * @author ycr
 */
@ExtendWith(OutputCaptureExtension.class)
class RateLimiterAutoConfigurationTest {

    private static final String REDISSON_BOOT4_AUTOCONFIG =
            "org.redisson.spring.starter.RedissonAutoConfigurationV4";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RateLimiterAutoConfiguration.class));

    @Test
    @DisplayName("存在Redisson时默认应装配切面")
    void shouldRegisterAspectByDefaultWhenRedissonPresent() {
        runner.withUserConfiguration(RedissonConfig.class)
                .run(context -> assertThat(context).hasSingleBean(RateLimiterAspect.class));
    }

    @Test
    @DisplayName("显式关闭时不应装配切面")
    void shouldNotRegisterAspectWhenDisabled() {
        runner.withUserConfiguration(RedissonConfig.class)
                .withPropertyValues("ycr.ratelimiter.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(RateLimiterAspect.class));
    }

    @Test
    @DisplayName("无Redisson且未显式开启时应静默跳过")
    void shouldSkipQuietlyWithoutRedissonByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(RateLimiterAspect.class);
        });
    }

    @Test
    @DisplayName("显式开启但无Redisson时应启动失败")
    void shouldFailWhenEnabledWithoutRedissonClient() {
        runner.withPropertyValues("ycr.ratelimiter.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "ycr.ratelimiter.enabled=true requires a RedissonClient; "
                                    + "configure ycr-starter-redis and Redis");
                });
    }

    @Test
    @DisplayName("限流与幂等自动配置顺序均应对齐RedissonAutoConfigurationV4")
    void shouldOrderAfterRedissonAutoConfigurationV4() {
        AutoConfiguration rateLimiterMeta = RateLimiterAutoConfiguration.class.getAnnotation(AutoConfiguration.class);
        AutoConfiguration idempotentMeta = IdempotentAutoConfiguration.class.getAnnotation(AutoConfiguration.class);
        assertThat(rateLimiterMeta).isNotNull();
        assertThat(rateLimiterMeta.afterName()).contains(REDISSON_BOOT4_AUTOCONFIG);
        assertThat(idempotentMeta).isNotNull();
        assertThat(idempotentMeta.afterName()).contains(REDISSON_BOOT4_AUTOCONFIG);
    }

    @Test
    @DisplayName("默认缺少Redisson时应不装配并输出条件与日志诊断")
    void shouldRecordDiagnosticWhenRedissonMissingByDefault(CapturedOutput output) {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(RateLimiterAspect.class);

            ConditionEvaluationReport report = ConditionEvaluationReport.get(context.getBeanFactory());
            assertThat(report.getConditionAndOutcomesBySource().entrySet())
                    .anySatisfy(entry -> {
                        assertThat(entry.getKey()).contains("RateLimiterAutoConfiguration").contains("rateLimiterAspect");
                        assertThat(entry.getValue().isFullMatch()).isFalse();
                        assertThat(entry.getValue()).anySatisfy(outcome ->
                                assertThat(outcome.getOutcome().getMessage()).contains("RedissonClient"));
                    });
            assertThat(output.getOut()).contains("ycr.ratelimiter").contains("RedissonClient");
        });
    }

    @Test
    @DisplayName("显式关闭且缺少Redisson时应正常启动且不输出缺依赖诊断")
    void shouldStartCleanlyWhenDisabledWithoutRedissonClient(CapturedOutput output) {
        runner.withPropertyValues("ycr.ratelimiter.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(RateLimiterAspect.class);
                    assertThat(output.getOut()).doesNotContain("ycr.ratelimiter 未装配");
                });
    }

    @Test
    @DisplayName("多RedissonClient候选存在Primary时应正常装配限流切面")
    void shouldUsePrimaryRedissonClientWhenMultipleCandidatesExist() {
        runner.withUserConfiguration(PrimaryCandidatesConfig.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RateLimiterAspect.class);
                });
    }

    @Test
    @DisplayName("多RedissonClient候选无Primary产生歧义时应启动失败")
    void shouldFailWhenMultipleRedissonClientsHaveNoPrimary() {
        runner.withUserConfiguration(AmbiguousCandidatesConfig.class)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(NoUniqueBeanDefinitionException.class);
                });
    }

    @Test
    @DisplayName("无Redis的Web切片上下文应跳过限流装配并输出诊断")
    void shouldBackOffCleanlyInWebSliceWithoutRedissonClient(CapturedOutput output) {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RateLimiterAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(RateLimiterAspect.class);
                    assertThat(output.getOut()).contains("ycr.ratelimiter").contains("RedissonClient");
                });
    }

    @Configuration
    static class RedissonConfig {
        @Bean(destroyMethod = "")
        RedissonClient redissonClient() {
            return mock(RedissonClient.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PrimaryCandidatesConfig {
        @Bean(destroyMethod = "")
        @Primary
        RedissonClient primaryRedissonClient() {
            return mock(RedissonClient.class);
        }

        @Bean(destroyMethod = "")
        RedissonClient secondaryRedissonClient() {
            return mock(RedissonClient.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class AmbiguousCandidatesConfig {
        @Bean(destroyMethod = "")
        RedissonClient firstRedissonClient() {
            return mock(RedissonClient.class);
        }

        @Bean(destroyMethod = "")
        RedissonClient secondRedissonClient() {
            return mock(RedissonClient.class);
        }
    }
}
