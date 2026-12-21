package com.ycr.framework.encrypt.key;

import com.ycr.framework.encrypt.autoconfigure.EncryptAutoConfiguration;
import com.ycr.framework.encrypt.handler.AesEncryptHandler;
import com.ycr.framework.encrypt.handler.EncryptHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.crypto.spec.SecretKeySpec;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link KeyProvider} SPI 动态轮换与 fail-closed 行为测试。
 *
 * @author ycr
 */
class KeyProviderTest {

    @Test
    @DisplayName("动态 KeyProvider 轮换后新写用新密钥且旧密文仍可读，旧密钥撤销后 fail-closed")
    void shouldSupportDynamicKeyRotationAndFailClosedOnRevokedKey() {
        Map<String, SecretKeySpec> store = new ConcurrentHashMap<>();
        store.put("k1", StaticKeyProvider.parseAesKey("1234567890123456"));
        store.put("k2", StaticKeyProvider.parseAesKey("abcdefghijklmnop"));
        AtomicReference<String> active = new AtomicReference<>("k1");

        KeyProvider dynamicProvider = new KeyProvider() {
            @Override
            public String currentKeyId() {
                return active.get();
            }

            @Override
            public SecretKeySpec getKey(String keyId) {
                return store.get(keyId);
            }
        };

        AesEncryptHandler handler = new AesEncryptHandler(dynamicProvider);
        String cipherV1 = handler.encrypt("secret-v1");
        assertThat(cipherV1).startsWith("ycr:v1:aes-gcm:k1:");

        active.set("k2");
        String cipherV2 = handler.encrypt("secret-v2");
        assertThat(cipherV2).startsWith("ycr:v1:aes-gcm:k2:");

        assertThat(handler.decrypt(cipherV1)).isEqualTo("secret-v1");
        assertThat(handler.decrypt(cipherV2)).isEqualTo("secret-v2");

        // 撤销旧密钥后必须 fail-closed
        store.remove("k1");
        assertThatThrownBy(() -> handler.decrypt(cipherV1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知 key-id");
    }

    @Test
    @DisplayName("注册自定义 KeyProvider Bean 时无需配置静态 aes-key 即可自动装配")
    void shouldAutoConfigureWithCustomKeyProviderBean() {
        KeyProvider provider = new StaticKeyProvider("kms-1", Map.of("kms-1", "1234567890123456"), "kms-1");
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(EncryptAutoConfiguration.class))
                .withPropertyValues("ycr.encrypt.enabled=true")
                .withBean(KeyProvider.class, () -> provider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    EncryptHandler handler = context.getBean(EncryptHandler.class);
                    String cipher = handler.encrypt("hello-kms");
                    assertThat(cipher).startsWith("ycr:v1:aes-gcm:kms-1:");
                    assertThat(handler.decrypt(cipher)).isEqualTo("hello-kms");
                });
    }
}
