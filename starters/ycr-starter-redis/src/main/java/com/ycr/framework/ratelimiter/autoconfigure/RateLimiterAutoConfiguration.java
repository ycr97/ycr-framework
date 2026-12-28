package com.ycr.framework.ratelimiter.autoconfigure;

import com.ycr.framework.ratelimiter.aop.RateLimiterAspect;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * 限流自动配置（Level 1 注解触发能力）
 *
 * <p>在 Redisson Boot 4 自动配置之后执行：容器存在 {@link RedissonClient} 时默认装配
 * {@link RateLimiterAspect}，可通过 {@code ycr.ratelimiter.enabled=false} 关闭；缺
 * {@link RedissonClient} 时默认不装配并输出诊断，显式设置 {@code ycr.ratelimiter.enabled=true}
 * 但缺失 {@link RedissonClient} 时快速失败。</p>
 *
 * @author ycr
 */
@Slf4j
@AutoConfiguration(afterName = "org.redisson.spring.starter.RedissonAutoConfigurationV4")
@ConditionalOnClass(RedissonClient.class)
@EnableConfigurationProperties(RateLimiterProperties.class)
public class RateLimiterAutoConfiguration {

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "ycr.ratelimiter", name = "enabled", havingValue = "true", matchIfMissing = true)
    public RateLimiterAspect rateLimiterAspect(RateLimiterProperties properties,
                                               RedissonClient redissonClient,
                                               ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new RateLimiterAspect(properties, redissonClient, meterRegistryProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(RedissonClient.class)
    @ConditionalOnProperty(prefix = "ycr.ratelimiter", name = "enabled", havingValue = "true", matchIfMissing = true)
    public InitializingBean rateLimiterMissingRedissonClient(Environment environment) {
        return () -> {
            if (Binder.get(environment).bind("ycr.ratelimiter.enabled", Boolean.class).orElse(false)) {
                throw new IllegalStateException(
                        "ycr.ratelimiter.enabled=true requires a RedissonClient; configure ycr-starter-redis and Redis");
            }
            log.info("[YCR] ycr.ratelimiter 未装配：容器缺少 RedissonClient（默认跳过；如需强校验请显式配置 ycr.ratelimiter.enabled=true）");
        };
    }
}
