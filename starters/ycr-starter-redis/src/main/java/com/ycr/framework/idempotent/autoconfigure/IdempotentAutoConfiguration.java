package com.ycr.framework.idempotent.autoconfigure;

import com.ycr.framework.idempotent.aop.IdempotentAspect;
import io.micrometer.core.instrument.MeterRegistry;
import org.redisson.api.RedissonClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.core.env.Environment;

/**
 * 幂等自动配置（Level 1 注解触发能力）
 *
 * <p>容器存在 {@link RedissonClient} 时默认装配 {@link IdempotentAspect}，可通过
 * {@code ycr.idempotent.enabled=false} 关闭；显式设置 {@code ycr.idempotent.enabled=true}
 * 但缺失 {@link RedissonClient} 时快速失败。</p>
 *
 * @author ycr
 */
@Slf4j
@AutoConfiguration(afterName = "org.redisson.spring.starter.RedissonAutoConfigurationV4")
@ConditionalOnClass(RedissonClient.class)
@EnableConfigurationProperties(IdempotentProperties.class)
public class IdempotentAutoConfiguration {

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ycr.idempotent", name = "enabled", havingValue = "true", matchIfMissing = true)
    public IdempotentAspect idempotentAspect(IdempotentProperties properties,
                                             RedissonClient redissonClient,
                                             ObjectProvider<MeterRegistry> meterRegistryProvider,
                                             Environment environment) {
        return new IdempotentAspect(
                properties,
                redissonClient,
                meterRegistryProvider.getIfAvailable(),
                environment.getProperty("spring.application.name"));
    }

    @Bean
    @ConditionalOnBean(IdempotentAspect.class)
    public TransactionExecutionListener idempotentTransactionListener(IdempotentAspect aspect) {
        return aspect.transactionListener();
    }

    @Bean
    @ConditionalOnMissingBean(RedissonClient.class)
    @ConditionalOnProperty(prefix = "ycr.idempotent", name = "enabled", havingValue = "true", matchIfMissing = true)
    public InitializingBean idempotentMissingRedissonClient(Environment environment) {
        return () -> {
            if (environment.getProperty("ycr.idempotent.enabled", Boolean.class, false)) {
                throw new IllegalStateException(
                        "ycr.idempotent.enabled=true requires a RedissonClient; configure ycr-starter-redis and Redis");
            }
            log.info("[YCR] ycr.idempotent 未装配：容器缺少 RedissonClient");
        };
    }
}
