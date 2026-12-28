package com.ycr.framework.encrypt.autoconfigure;

import com.ycr.framework.encrypt.context.EncryptHandlerHolder;
import com.ycr.framework.encrypt.enums.EncryptAlgorithm;
import com.ycr.framework.encrypt.handler.AesEncryptHandler;
import com.ycr.framework.encrypt.handler.EncryptHandler;
import com.ycr.framework.encrypt.key.KeyProvider;
import com.ycr.framework.encrypt.key.StaticKeyProvider;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 加解密自动配置
 *
 * <p>优先使用业务注册的自定义 {@link KeyProvider}（如 KMS/Vault 适配），未提供时回退到静态配置密钥环；
 * 也可直接注册自定义 {@link EncryptHandler} 完全替换引擎。</p>
 *
 * @author ycr
 */
@AutoConfiguration
@EnableConfigurationProperties(EncryptProperties.class)
@ConditionalOnProperty(prefix = "ycr.encrypt", name = "enabled", havingValue = "true")
public class EncryptAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public EncryptHandler encryptHandler(EncryptProperties properties,
                                         ObjectProvider<KeyProvider> keyProviderObjectProvider) {
        if (properties.getAlgorithm() != EncryptAlgorithm.AES) {
            throw new IllegalStateException("ycr.encrypt.algorithm 当前仅支持 AES");
        }
        KeyProvider customProvider = keyProviderObjectProvider.getIfAvailable();
        if (customProvider != null) {
            return new AesEncryptHandler(customProvider);
        }
        Map<String, String> keys = new LinkedHashMap<>(properties.getKeys());
        if (keys.isEmpty()) {
            if (!StringUtils.hasText(properties.getAesKey())) {
                throw new IllegalStateException(
                        "ycr.encrypt.enabled=true requires ycr.encrypt.aes-key, ycr.encrypt.keys, "
                                + "a KeyProvider bean, or a custom EncryptHandler bean");
            }
            keys.put(properties.getCurrentKeyId(), properties.getAesKey());
        } else if (StringUtils.hasText(properties.getAesKey())) {
            throw new IllegalStateException("ycr.encrypt.aes-key 与 ycr.encrypt.keys 不得同时配置");
        }
        return new AesEncryptHandler(new StaticKeyProvider(
                properties.getCurrentKeyId(), keys, properties.getLegacyKeyId()));
    }

    @Bean
    @ConditionalOnBean(EncryptHandler.class)
    @ConditionalOnMissingBean
    public EncryptHandlerLifecycle encryptHandlerLifecycle(EncryptHandler encryptHandler) {
        return new EncryptHandlerLifecycle(encryptHandler);
    }

    /**
     * {@link EncryptHandlerHolder} 容器生命周期绑定器。
     *
     * <p>容器启动时绑定当前 {@link EncryptHandler}，容器关闭时仅按本次绑定身份原子解绑，
     * 避免多容器交错关闭误清其他容器绑定。</p>
     */
    public static class EncryptHandlerLifecycle implements InitializingBean, DisposableBean {

        private final EncryptHandler encryptHandler;
        private final AtomicReference<Runnable> unbindAction = new AtomicReference<>();

        public EncryptHandlerLifecycle(EncryptHandler encryptHandler) {
            this.encryptHandler = encryptHandler;
        }

        @Override
        public void afterPropertiesSet() {
            unbindAction.set(EncryptHandlerHolder.bind(encryptHandler));
        }

        @Override
        public void destroy() {
            Runnable unbind = unbindAction.getAndSet(null);
            if (unbind != null) {
                unbind.run();
            }
        }
    }
}
