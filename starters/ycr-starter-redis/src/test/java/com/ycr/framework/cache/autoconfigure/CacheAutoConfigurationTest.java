package com.ycr.framework.cache.autoconfigure;

import com.ycr.framework.cache.util.RedisUtils;
import com.ycr.framework.idempotent.aop.IdempotentAspect;
import com.ycr.framework.idempotent.autoconfigure.IdempotentAutoConfiguration;
import com.ycr.framework.ratelimiter.aop.RateLimiterAspect;
import com.ycr.framework.ratelimiter.autoconfigure.RateLimiterAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Proxy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 缓存模块自动配置、生命周期与切片测试。
 *
 * @author ycr
 */
@ExtendWith(OutputCaptureExtension.class)
class CacheAutoConfigurationTest {

    private static final String REDISSON_BOOT4_AUTOCONFIG =
            "org.redisson.spring.starter.RedissonAutoConfigurationV4";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CacheAutoConfiguration.class));

    @AfterEach
    void resetRedisUtils() {
        RedisUtils.setRedissonClient(null);
    }

    @Test
    @DisplayName("有Redisson时初始化工具类且关闭时不装配")
    void shouldMatchExpectedBehavior001() {
        RedissonClient client = (RedissonClient) Proxy.newProxyInstance(
                RedissonClient.class.getClassLoader(),
                new Class<?>[]{RedissonClient.class},
                (proxy, method, args) -> null);
        ApplicationContextRunner withClientRunner = new ApplicationContextRunner()
                .withBean(RedissonClient.class, () -> client)
                .withConfiguration(AutoConfigurations.of(CacheAutoConfiguration.class));

        withClientRunner.run(context -> {
            assertThat(context).hasSingleBean(CacheAutoConfiguration.class);
            assertThat(RedisUtils.getClient()).isSameAs(client);
        });
        withClientRunner.withPropertyValues("ycr.cache.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(CacheAutoConfiguration.class));
    }

    @Test
    @DisplayName("自动配置顺序应对齐RedissonAutoConfigurationV4")
    void shouldOrderAfterRedissonAutoConfigurationV4() {
        AutoConfiguration annotation = CacheAutoConfiguration.class.getAnnotation(AutoConfiguration.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.afterName()).contains(REDISSON_BOOT4_AUTOCONFIG);
    }

    @Test
    @DisplayName("显式开启但缺少RedissonClient时应快速失败")
    void shouldFailFastWhenExplicitlyEnabledWithoutRedissonClient() {
        runner.withPropertyValues("ycr.cache.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "ycr.cache.enabled=true requires a RedissonClient; configure ycr-starter-redis and Redis");
                });
    }

    @Test
    @DisplayName("默认缺少RedissonClient时应不装配并记录条件与日志诊断")
    void shouldSkipWithDiagnosticWhenRedissonMissingByDefault(CapturedOutput output) {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(CacheAutoConfiguration.RedisUtilsLifecycle.class);
            assertThatThrownBy(RedisUtils::getClient).isInstanceOf(IllegalStateException.class);

            ConditionEvaluationReport report = ConditionEvaluationReport.get(context.getBeanFactory());
            assertThat(report.getConditionAndOutcomesBySource().entrySet())
                    .anySatisfy(entry -> {
                        assertThat(entry.getKey()).contains("CacheAutoConfiguration").contains("redisUtilsLifecycle");
                        assertThat(entry.getValue().isFullMatch()).isFalse();
                        assertThat(entry.getValue()).anySatisfy(outcome ->
                                assertThat(outcome.getOutcome().getMessage()).contains("RedissonClient"));
                    });
            assertThat(output.getOut()).contains("ycr.cache").contains("RedissonClient");
        });
    }

    @Test
    @DisplayName("显式关闭且缺少RedissonClient时应正常启动且不装配")
    void shouldStartCleanlyWhenDisabledWithoutRedissonClient(CapturedOutput output) {
        runner.withPropertyValues("ycr.cache.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(CacheAutoConfiguration.class);
                    assertThat(context).doesNotHaveBean(CacheAutoConfiguration.RedisUtilsLifecycle.class);
                    assertThat(output.getOut()).doesNotContain("ycr.cache 未装配");
                });
    }

    @Test
    @DisplayName("多RedissonClient候选存在Primary时应绑定Primary实例")
    void shouldBindPrimaryRedissonClientWhenMultipleCandidatesExist() {
        runner.withUserConfiguration(PrimaryCandidatesConfig.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(CacheAutoConfiguration.RedisUtilsLifecycle.class);
                    RedissonClient primary = context.getBean("primaryRedissonClient", RedissonClient.class);
                    assertThat(RedisUtils.getClient()).isSameAs(primary);
                    assertThat(RedisUtils.getClient()).isSameAs(context.getBean(RedissonClient.class));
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
    @DisplayName("真实容器启动绑定应跨线程可见且容器关闭时仅解绑而不代关客户端")
    void shouldBeVisibleAcrossThreadsAndUnbindWithoutClosingClientOnContainerClose() throws Exception {
        RedissonClient client = mock(RedissonClient.class);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (AnnotationConfigApplicationContext context = startRealCacheContext(client)) {
            Future<RedissonClient> seen = executor.submit(RedisUtils::getClient);
            assertThat(seen.get(5, TimeUnit.SECONDS)).isSameAs(client);

            context.close();

            Future<Throwable> afterClose = executor.submit(() -> {
                try {
                    RedisUtils.getClient();
                    return null;
                } catch (Throwable ex) {
                    return ex;
                }
            });
            assertThat(afterClose.get(5, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
            // 通过 registerBean 注册避免 Spring @Bean 推断 shutdown，严格证明解绑逻辑不代关客户端
            verify(client, never()).shutdown();
            verify(client, never()).shutdown(anyLong(), anyLong(), any(TimeUnit.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("真实双容器交错关闭及重启时应仅按绑定实例解绑且绝不代关客户端")
    void shouldUnbindOnlyMatchingBindingAcrossInterleavedAndRestartedContainers() {
        RedissonClient firstClient = mock(RedissonClient.class);
        RedissonClient secondClient = mock(RedissonClient.class);
        AnnotationConfigApplicationContext first = startRealCacheContext(firstClient);
        AnnotationConfigApplicationContext second = null;
        try {
            assertThat(RedisUtils.getClient()).isSameAs(firstClient);

            second = startRealCacheContext(secondClient);
            assertThat(RedisUtils.getClient()).isSameAs(secondClient);

            // 先关闭旧容器，不得误清新容器绑定
            first.close();
            assertThat(RedisUtils.getClient()).isSameAs(secondClient);

            // 再关闭新容器，静态引用应解除且不代关任何客户端
            second.close();
            assertThatThrownBy(RedisUtils::getClient).isInstanceOf(IllegalStateException.class);
        } finally {
            closeQuietly(second);
            closeQuietly(first);
        }

        // 共享同一客户端实例的两次容器交错关闭：旧容器关闭不得误清新容器
        RedissonClient sharedClient = mock(RedissonClient.class);
        AnnotationConfigApplicationContext sharedFirst = startRealCacheContext(sharedClient);
        AnnotationConfigApplicationContext sharedSecond = null;
        try {
            sharedSecond = startRealCacheContext(sharedClient);
            sharedFirst.close();
            assertThat(RedisUtils.getClient()).isSameAs(sharedClient);

            sharedSecond.close();
            assertThatThrownBy(RedisUtils::getClient).isInstanceOf(IllegalStateException.class);
        } finally {
            closeQuietly(sharedSecond);
            closeQuietly(sharedFirst);
        }

        // 容器关闭后重启应重新绑定新客户端
        RedissonClient restartedClient = mock(RedissonClient.class);
        try (AnnotationConfigApplicationContext restarted = startRealCacheContext(restartedClient)) {
            assertThat(RedisUtils.getClient()).isSameAs(restartedClient);
        }
        assertThatThrownBy(RedisUtils::getClient).isInstanceOf(IllegalStateException.class);

        verify(firstClient, never()).shutdown();
        verify(secondClient, never()).shutdown();
        verify(sharedClient, never()).shutdown();
        verify(restartedClient, never()).shutdown();
    }

    @Test
    @DisplayName("无Redis的Web切片上下文应正常启动并跳过Redis能力且显式开启快速失败")
    void shouldBackOffCleanlyInWebSliceWithoutRedissonClient(CapturedOutput output) {
        WebApplicationContextRunner webSliceRunner = new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        CacheAutoConfiguration.class,
                        RateLimiterAutoConfiguration.class,
                        IdempotentAutoConfiguration.class))
                .withUserConfiguration(WebSliceControllerConfig.class);

        webSliceRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(CacheAutoConfiguration.RedisUtilsLifecycle.class);
            assertThat(context).doesNotHaveBean(RateLimiterAspect.class);
            assertThat(context).doesNotHaveBean(IdempotentAspect.class);
            assertThat(output.getOut()).contains("ycr.cache").contains("ycr.ratelimiter");

            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(context.getBean(SliceProbeController.class)).build();
            mockMvc.perform(get("/slice/ping"))
                    .andExpect(status().isOk())
                    .andExpect(content().string("pong"));
        });

        webSliceRunner.withPropertyValues("ycr.cache.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "ycr.cache.enabled=true requires a RedissonClient; configure ycr-starter-redis and Redis");
                });
    }

    @Test
    @DisplayName("真实Boot容器排除RedissonAutoConfigurationV4时应默认跳过有诊断且关闭可用")
    void shouldHandleMissingRedissonInBootSliceWithoutRedissonAutoConfiguration(CapturedOutput output) {
        try (ConfigurableApplicationContext context = startBootSliceContext()) {
            assertThat(context.getBeanNamesForType(RedissonClient.class)).isEmpty();
            assertThat(context.getBeanNamesForType(CacheAutoConfiguration.RedisUtilsLifecycle.class)).isEmpty();
            assertThat(context.getBeanNamesForType(RateLimiterAspect.class)).isEmpty();
            assertThat(context.getBeanNamesForType(IdempotentAspect.class)).isEmpty();
            assertThatThrownBy(RedisUtils::getClient).isInstanceOf(IllegalStateException.class);
            assertThat(output.getOut()).contains("ycr.cache").contains("RedissonClient");
        }

        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = startBootSliceContext("ycr.cache.enabled=true")) {
                // 启动阶段应快速失败
            }
        }).hasRootCauseMessage(
                "ycr.cache.enabled=true requires a RedissonClient; configure ycr-starter-redis and Redis");

        try (ConfigurableApplicationContext disabled = startBootSliceContext(
                "ycr.cache.enabled=false",
                "ycr.ratelimiter.enabled=false",
                "ycr.idempotent.enabled=false")) {
            assertThat(disabled.getBeanNamesForType(CacheAutoConfiguration.class)).isEmpty();
            assertThat(disabled.getBeanNamesForType(RateLimiterAspect.class)).isEmpty();
            assertThat(disabled.getBeanNamesForType(IdempotentAspect.class)).isEmpty();
        }
    }

    private AnnotationConfigApplicationContext startRealCacheContext(RedissonClient client) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(RedissonClient.class, () -> client);
        context.register(CacheAutoConfiguration.class);
        context.refresh();
        return context;
    }

    private ConfigurableApplicationContext startBootSliceContext(String... properties) {
        String[] allProps = new String[properties.length + 3];
        allProps[0] = "spring.main.register-shutdown-hook=false";
        allProps[1] = "spring.jmx.enabled=false";
        allProps[2] = "spring.autoconfigure.exclude=" + REDISSON_BOOT4_AUTOCONFIG;
        System.arraycopy(properties, 0, allProps, 3, properties.length);
        return new SpringApplicationBuilder(BootSliceApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .properties(allProps)
                .run();
    }

    private void closeQuietly(AnnotationConfigApplicationContext context) {
        if (context != null && context.isActive()) {
            context.close();
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class BootSliceApplication {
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

    @Configuration(proxyBeanMethods = false)
    static class WebSliceControllerConfig {

        @Bean
        SliceProbeController sliceProbeController() {
            return new SliceProbeController();
        }
    }

    @RestController
    static class SliceProbeController {

        @GetMapping("/slice/ping")
        String ping() {
            return "pong";
        }
    }
}
