package com.ycr.framework.idempotent.autoconfigure;

import com.ycr.framework.idempotent.aop.IdempotentAspect;
import io.micrometer.core.instrument.MeterRegistry;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 幂等自动配置（Level 1 注解触发能力）
 *
 * <p>容器存在 {@link RedissonClient} 时默认装配 {@link IdempotentAspect}，可通过
 * {@code ycr.idempotent.enabled=false} 关闭；显式设置 {@code ycr.idempotent.enabled=true}
 * 但缺失 {@link RedissonClient} 时快速失败。</p>
 *
 * @author ycr
 */
@AutoConfiguration
@ConditionalOnClass(RedissonClient.class)
@EnableConfigurationProperties(IdempotentProperties.class)
public class IdempotentAutoConfiguration {

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ycr.idempotent", name = "enabled", havingValue = "true", matchIfMissing = true)
    public IdempotentAspect idempotentAspect(IdempotentProperties properties,
                                             RedissonClient redissonClient,
                                             ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new IdempotentAspect(properties, redissonClient, meterRegistryProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(RedissonClient.class)
    @ConditionalOnProperty(prefix = "ycr.idempotent", name = "enabled", havingValue = "true")
    public Object idempotentMissingRedissonClient() {
        throw new IllegalStateException(
                "ycr.idempotent.enabled=true requires a RedissonClient; configure ycr-starter-redis and Redis");
    }
}
