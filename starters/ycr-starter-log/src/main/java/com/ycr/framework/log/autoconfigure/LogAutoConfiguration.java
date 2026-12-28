package com.ycr.framework.log.autoconfigure;

import com.ycr.framework.log.aop.LogAspect;
import com.ycr.framework.log.handler.IpRegionResolver;
import com.ycr.framework.log.handler.LogHandler;
import com.ycr.framework.log.handler.Slf4jLogHandler;
import com.ycr.framework.log.util.LogJsonSupport;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 操作日志自动配置
 *
 * <p>统一围绕 {@code @Log} 装配 {@link LogHandler}、{@link LogJsonSupport}、{@link IpRegionResolver}、
 * 可选异步执行器、可选 Micrometer 指标与 {@link LogAspect} 切面。通过 {@code ycr.log.enabled=false} 关闭。</p>
 *
 * @author ycr
 */
@Slf4j
@AutoConfiguration
@EnableConfigurationProperties(LogProperties.class)
@ConditionalOnProperty(prefix = "ycr.log", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LogAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.transaction.TransactionExecutionListener")
    static class TransactionConfiguration {
        @Bean
        LogAspect.CompletionListener logTransactionListener(LogAspect aspect) {
            return new LogAspect.CompletionListener(aspect);
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public LogHandler logHandler() {
        return new Slf4jLogHandler();
    }

    @Bean
    @ConditionalOnMissingBean
    public LogJsonSupport logJsonSupport(LogProperties properties, ObjectProvider<ObjectMapper> objectMapper) {
        return new LogJsonSupport(objectMapper.getIfAvailable(), properties.getSensitiveKeys());
    }

    @Bean
    @ConditionalOnMissingBean
    public IpRegionResolver ipRegionResolver() {
        return ip -> null;
    }

    @Bean("ycrLogExecutor")
    @ConditionalOnProperty(prefix = "ycr.log", name = "async", havingValue = "true")
    public Executor ycrLogExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(256);
        executor.setThreadNamePrefix("ycr-log-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    @Bean
    @ConditionalOnMissingBean
    public LogAspect logAspect(LogHandler logHandler,
                               LogProperties logProperties,
                               @Qualifier("ycrLogExecutor") ObjectProvider<Executor> logExecutorProvider,
                               LogJsonSupport logJsonSupport,
                               IpRegionResolver ipRegionResolver,
                               ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new LogAspect(logHandler, logProperties, logExecutorProvider.getIfAvailable(),
                logJsonSupport, ipRegionResolver, meterRegistryProvider.getIfAvailable());
    }
}
