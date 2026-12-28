package com.ycr.framework.cache.autoconfigure;

import com.ycr.framework.cache.util.RedisUtils;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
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
 * 缓存模块自动配置。
 *
 * <p>在 Redisson Boot 4 自动配置之后执行：容器存在 {@link RedissonClient} 时按 Spring 注入语义
 * （遵循 {@code @Primary}，多候选歧义直接报错）将客户端绑定到 {@link RedisUtils} 并在容器关闭时仅解除自身绑定、
 * 不代关客户端；可通过 {@code ycr.cache.enabled=false} 关闭；缺 {@link RedissonClient} 时默认不装配并输出诊断，
 * 显式设置 {@code ycr.cache.enabled=true} 但缺失 {@link RedissonClient} 时快速失败。</p>
 *
 * @author ycr
 */
@Slf4j
@AutoConfiguration(afterName = "org.redisson.spring.starter.RedissonAutoConfigurationV4")
@ConditionalOnClass(RedissonClient.class)
@EnableConfigurationProperties(CacheProperties.class)
@ConditionalOnProperty(prefix = "ycr.cache", name = "enabled", havingValue = "true", matchIfMissing = true)
public class CacheAutoConfiguration {

    @Bean
    @ConditionalOnBean(RedissonClient.class)
    @ConditionalOnMissingBean
    public RedisUtilsLifecycle redisUtilsLifecycle(RedissonClient redissonClient) {
        return new RedisUtilsLifecycle(redissonClient);
    }

    @Bean
    @ConditionalOnMissingBean(RedissonClient.class)
    public InitializingBean cacheMissingRedissonClientDiagnostic(Environment environment) {
        return () -> {
            if (Binder.get(environment).bind("ycr.cache.enabled", Boolean.class).orElse(false)) {
                throw new IllegalStateException(
                        "ycr.cache.enabled=true requires a RedissonClient; configure ycr-starter-redis and Redis");
            }
            log.info("[YCR] ycr.cache 未装配：容器缺少 RedissonClient（默认跳过；如需强校验请显式配置 ycr.cache.enabled=true）");
        };
    }

    /**
     * {@link RedisUtils} 容器生命周期绑定器。
     *
     * <p>容器启动时绑定 {@link RedissonClient}，容器关闭时仅按本次绑定实例解绑，绝不代关客户端。</p>
     */
    static final class RedisUtilsLifecycle implements DisposableBean {
        private final Runnable unbindAction;

        public RedisUtilsLifecycle(RedissonClient redissonClient) {
            this.unbindAction = RedisUtils.bindRedissonClient(redissonClient);
        }

        @Override
        public void destroy() {
            unbindAction.run();
        }
    }
}
