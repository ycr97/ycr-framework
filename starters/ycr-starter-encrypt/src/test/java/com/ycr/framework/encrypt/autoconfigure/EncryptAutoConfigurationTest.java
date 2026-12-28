package com.ycr.framework.encrypt.autoconfigure;

import com.ycr.framework.encrypt.context.EncryptHandlerHolder;
import com.ycr.framework.encrypt.handler.AesEncryptHandler;
import com.ycr.framework.encrypt.handler.EncryptHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EncryptAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(EncryptAutoConfiguration.class));

    @AfterEach
    void tearDown() {
        EncryptHandlerHolder.clear();
    }

    @Test
    @DisplayName("配置AesKey时应创建EncryptHandler并初始化Holder")
    void shouldMatchExpectedBehavior001() {
        contextRunner.withPropertyValues(
                        "ycr.encrypt.enabled=true",
                        "ycr.encrypt.aes-key=1234567890abcdef")
                .run(context -> {
                    assertThat(context).hasSingleBean(EncryptHandler.class);
                    assertThat(context).hasSingleBean(EncryptAutoConfiguration.EncryptHandlerLifecycle.class);
                    assertThat(EncryptHandlerHolder.getRequired()).isSameAs(context.getBean(EncryptHandler.class));
                });
    }

    @Test
    @DisplayName("默认不应创建EncryptHandler与Lifecycle")
    void shouldMatchExpectedBehavior002() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(EncryptHandler.class);
            assertThat(context).doesNotHaveBean(EncryptAutoConfiguration.EncryptHandlerLifecycle.class);
        });
    }

    @Test
    @DisplayName("显式开启但未配置AesKey时应启动失败")
    void shouldFailWhenEnabledWithoutKeyOrCustomHandler() {
        contextRunner.withPropertyValues("ycr.encrypt.enabled=true")
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseMessage(
                        "ycr.encrypt.enabled=true requires ycr.encrypt.aes-key, ycr.encrypt.keys, "
                                + "a KeyProvider bean, or a custom EncryptHandler bean"));
    }

    @Test
    @DisplayName("显式开启且提供自定义Handler时应初始化Holder")
    void shouldMatchExpectedBehavior004() {
        EncryptHandler custom = new EncryptHandler() {
            @Override
            public String encrypt(String plaintext) {
                return plaintext;
            }

            @Override
            public String decrypt(String ciphertext) {
                return ciphertext;
            }
        };
        contextRunner.withBean(EncryptHandler.class, () -> custom)
                .withPropertyValues("ycr.encrypt.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(EncryptAutoConfiguration.EncryptHandlerLifecycle.class);
                    assertThat(EncryptHandlerHolder.getRequired()).isSameAs(custom);
                });
    }

    @Test
    @DisplayName("密钥环应按current-key-id创建可轮换Handler")
    void keyRingShouldConfigureCurrentAndLegacyKeys() {
        contextRunner.withPropertyValues(
                        "ycr.encrypt.enabled=true",
                        "ycr.encrypt.current-key-id=key-2026",
                        "ycr.encrypt.legacy-key-id=key-2025",
                        "ycr.encrypt.keys.key-2025=1234567890abcdef",
                        "ycr.encrypt.keys.key-2026=abcdef1234567890")
                .run(context -> {
                    assertThat(context).hasSingleBean(EncryptHandler.class);
                    String encrypted = context.getBean(EncryptHandler.class).encrypt("secret");
                    assertThat(encrypted).startsWith("ycr:v1:aes-gcm:key-2026:");
                });
    }

    @Test
    @DisplayName("单密钥和密钥环同时配置时应拒绝启动")
    void ambiguousKeyConfigurationShouldFailFast() {
        contextRunner.withPropertyValues(
                        "ycr.encrypt.enabled=true",
                        "ycr.encrypt.aes-key=1234567890abcdef",
                        "ycr.encrypt.keys.default=abcdef1234567890")
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseMessage(
                        "ycr.encrypt.aes-key 与 ycr.encrypt.keys 不得同时配置"));
    }

    @Test
    @DisplayName("真实双容器交错关闭时旧容器不得误清新容器绑定")
    void interleavedRealContainersShouldUnbindOnlyOwnedBinding() {
        ConfigurableApplicationContext first = startRealBootContext(
                "ycr.encrypt.enabled=true",
                "ycr.encrypt.aes-key=1234567890abcdef");
        ConfigurableApplicationContext second = null;
        try {
            EncryptHandler firstHandler = first.getBean(EncryptHandler.class);
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(firstHandler);

            second = startRealBootContext(
                    "ycr.encrypt.enabled=true",
                    "ycr.encrypt.aes-key=abcdef1234567890");
            EncryptHandler secondHandler = second.getBean(EncryptHandler.class);
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(secondHandler);

            // 先关闭旧容器，不得误清新容器绑定
            first.close();
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(secondHandler);
            String cipher = EncryptHandlerHolder.getRequired().encrypt("hello");
            assertThat(secondHandler.decrypt(cipher)).isEqualTo("hello");

            // 再关闭新容器，Holder 应释放当前引用
            second.close();
            assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);
        } finally {
            closeQuietly(second);
            closeQuietly(first);
        }
    }

    @Test
    @DisplayName("真实双容器先关闭新容器后再关闭旧容器时不应残留引用")
    void closingNewerRealContainerFirstShouldLeaveNoStaleReference() {
        ConfigurableApplicationContext first = startRealBootContext(
                "ycr.encrypt.enabled=true",
                "ycr.encrypt.aes-key=1234567890abcdef");
        ConfigurableApplicationContext second = null;
        try {
            second = startRealBootContext(
                    "ycr.encrypt.enabled=true",
                    "ycr.encrypt.aes-key=abcdef1234567890");
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(second.getBean(EncryptHandler.class));

            second.close();
            assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);

            first.close();
            assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);
        } finally {
            closeQuietly(second);
            closeQuietly(first);
        }
    }

    @Test
    @DisplayName("真实双容器共享同一EncryptHandler实例交错关闭时应按绑定身份独立解绑")
    void interleavedRealContainersSharingSameHandlerInstanceShouldUnbindByIdentity() {
        EncryptHandler sharedHandler = new AesEncryptHandler("1234567890abcdef");
        ConfigurableApplicationContext first = startRealBootContext(sharedHandler, "ycr.encrypt.enabled=true");
        ConfigurableApplicationContext second = null;
        try {
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(sharedHandler);

            second = startRealBootContext(sharedHandler, "ycr.encrypt.enabled=true");
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(sharedHandler);

            // 旧容器关闭不得误清新容器对同一 Handler 实例的绑定
            first.close();
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(sharedHandler);

            second.close();
            assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);
        } finally {
            closeQuietly(second);
            closeQuietly(first);
        }
    }

    @Test
    @DisplayName("真实容器关闭并重启后应无旧引用且按新配置生效")
    void restartedRealContainerShouldNotRetainStaleReference() {
        EncryptHandler firstHandler;
        try (ConfigurableApplicationContext first = startRealBootContext(
                "ycr.encrypt.enabled=true",
                "ycr.encrypt.aes-key=1234567890abcdef")) {
            firstHandler = first.getBean(EncryptHandler.class);
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(firstHandler);
        }
        // 关闭后无需人工清理即应解绑
        assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);

        // 重启为默认关闭状态时不得残留旧容器引用
        try (ConfigurableApplicationContext disabled = startRealBootContext()) {
            assertThat(disabled.getBeanNamesForType(EncryptHandler.class)).isEmpty();
            assertThat(disabled.getBeanNamesForType(EncryptAutoConfiguration.EncryptHandlerLifecycle.class)).isEmpty();
            assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);
        }

        // 再次开启重启后应绑定全新实例，关闭后再次解绑
        try (ConfigurableApplicationContext restarted = startRealBootContext(
                "ycr.encrypt.enabled=true",
                "ycr.encrypt.aes-key=abcdef1234567890")) {
            EncryptHandler restartedHandler = restarted.getBean(EncryptHandler.class);
            assertThat(restartedHandler).isNotSameAs(firstHandler);
            assertThat(EncryptHandlerHolder.getRequired()).isSameAs(restartedHandler);
        }
        assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("真实容器显式开启但缺少密钥配置或选择占位算法时应拒绝启动且不残留引用")
    void realContainerShouldRejectMissingKeyOrUnsupportedAlgorithmWithoutStaleReference() {
        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = startRealBootContext("ycr.encrypt.enabled=true")) {
                // 启动阶段应快速失败
            }
        }).hasRootCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage(
                        "ycr.encrypt.enabled=true requires ycr.encrypt.aes-key, ycr.encrypt.keys, "
                                + "a KeyProvider bean, or a custom EncryptHandler bean");
        assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = startRealBootContext(
                    "ycr.encrypt.enabled=true",
                    "ycr.encrypt.algorithm=SM4",
                    "ycr.encrypt.aes-key=1234567890abcdef")) {
                // SM4 占位算法应拒绝启动
            }
        }).hasRootCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("ycr.encrypt.algorithm 当前仅支持 AES");
        assertThatThrownBy(EncryptHandlerHolder::getRequired).isInstanceOf(IllegalStateException.class);
    }

    private ConfigurableApplicationContext startRealBootContext(String... properties) {
        return startRealBootContext(null, properties);
    }

    private ConfigurableApplicationContext startRealBootContext(
            EncryptHandler customHandler, String... properties) {
        String[] allProps = new String[properties.length + 2];
        allProps[0] = "spring.main.register-shutdown-hook=false";
        allProps[1] = "spring.jmx.enabled=false";
        System.arraycopy(properties, 0, allProps, 2, properties.length);
        SpringApplicationBuilder builder = new SpringApplicationBuilder(RealBootApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .properties(allProps);
        if (customHandler != null) {
            builder.initializers(new ApplicationContextInitializer<GenericApplicationContext>() {
                @Override
                public void initialize(GenericApplicationContext applicationContext) {
                    applicationContext.registerBean(EncryptHandler.class, () -> customHandler);
                }
            });
        }
        return builder.run();
    }

    private void closeQuietly(ConfigurableApplicationContext context) {
        if (context != null && context.isActive()) {
            context.close();
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class RealBootApplication {
    }
}
