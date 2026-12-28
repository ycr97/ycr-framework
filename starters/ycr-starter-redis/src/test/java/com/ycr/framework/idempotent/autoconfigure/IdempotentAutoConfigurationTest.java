package com.ycr.framework.idempotent.autoconfigure;

import com.ycr.framework.idempotent.annotation.Idempotent;
import com.ycr.framework.idempotent.aop.IdempotentAspect;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * IdempotentAutoConfiguration 装配与开关测试
 *
 * @author ycr
 */
class IdempotentAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IdempotentAutoConfiguration.class));

    @Test
    @DisplayName("存在Redisson时默认应装配切面")
    void shouldRegisterAspectByDefaultWhenRedissonPresent() {
        runner.withUserConfiguration(RedissonConfig.class)
                .run(context -> assertThat(context).hasSingleBean(IdempotentAspect.class));
    }

    @Test
    @DisplayName("显式关闭时不应装配切面")
    void shouldNotRegisterAspectWhenDisabled() {
        runner.withUserConfiguration(RedissonConfig.class)
                .withPropertyValues("ycr.idempotent.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(IdempotentAspect.class));
    }

    @Test
    @DisplayName("无Redisson且未显式开启时应静默跳过")
    void shouldSkipQuietlyWithoutRedissonByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(IdempotentAspect.class);
        });
    }

    @Test
    @DisplayName("显式开启但无Redisson时应启动失败")
    void shouldFailWhenEnabledWithoutRedissonClient() {
        runner.withPropertyValues("ycr.idempotent.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseMessage(
                            "ycr.idempotent.enabled=true requires a RedissonClient; "
                                    + "configure ycr-starter-redis and Redis");
                });
    }

    @Test
    @DisplayName("自动装配应注入spring.application.name实现跨应用幂等键隔离")
    void shouldIsolateKeysByApplicationNameFromAutoConfiguration() {
        String keyAppA = captureKeyForApplication("order-service");
        String keyAppB = captureKeyForApplication("payment-service");

        assertThat(keyAppA).isNotBlank();
        assertThat(keyAppB).isNotBlank();
        assertThat(keyAppA).isNotEqualTo(keyAppB);
        assertThat(keyAppA).doesNotContain("order-service");
        assertThat(keyAppB).doesNotContain("payment-service");
    }

    @SuppressWarnings("unchecked")
    private String captureKeyForApplication(String applicationName) {
        RedissonClient client = mock(RedissonClient.class);
        RBucket<Object> bucket = mock(RBucket.class);
        when(client.getBucket(anyString())).thenReturn((RBucket) bucket);
        when(bucket.trySet(any(), anyLong(), any(TimeUnit.class))).thenReturn(true);

        AtomicReference<String> captured = new AtomicReference<>();
        runner.withBean(RedissonClient.class, () -> client)
                .withPropertyValues("spring.application.name=" + applicationName)
                .run(context -> {
                    IdempotentAspect aspect = context.getBean(IdempotentAspect.class);
                    AspectJProxyFactory factory = new AspectJProxyFactory(new SampleTarget());
                    factory.addAspect(aspect);
                    SampleTarget proxy = factory.getProxy();
                    proxy.submit("ORD-1");

                    ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
                    verify(client).getBucket(captor.capture());
                    captured.set(captor.getValue());
                });
        return captured.get();
    }

    @Configuration
    static class RedissonConfig {
        @Bean
        RedissonClient redissonClient() {
            return mock(RedissonClient.class);
        }
    }

    static class SampleTarget {

        @Idempotent(key = "#orderId")
        public String submit(String orderId) {
            return orderId;
        }
    }
}
