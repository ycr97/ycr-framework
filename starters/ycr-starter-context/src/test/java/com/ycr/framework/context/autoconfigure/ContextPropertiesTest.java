package com.ycr.framework.context.autoconfigure;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ContextProperties 配置测试。
 *
 * @author ycr
 */
class ContextPropertiesTest {

    @Test
    @DisplayName("默认无旧云端配置键时应正常绑定ContextProperties")
    void shouldBindCleanDefaultContextProperties() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ContextAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ContextProperties.class);
                });
    }
}
