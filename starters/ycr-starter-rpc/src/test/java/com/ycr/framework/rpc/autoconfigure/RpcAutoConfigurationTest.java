package com.ycr.framework.rpc.autoconfigure;

import com.ycr.framework.context.autoconfigure.ContextAutoConfiguration;
import com.ycr.framework.json.autoconfigure.JacksonAutoConfiguration;
import com.ycr.framework.rpc.client.YcrRpcClientFactory;
import com.ycr.framework.rpc.error.RpcResponseErrorHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class RpcAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    ContextAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    RpcAutoConfiguration.class));

    @Test
    @DisplayName("默认应装配RpcResponseErrorHandler与YcrRpcClientFactory")
    void shouldRegisterRpcBeansByDefault() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(RpcResponseErrorHandler.class);
            assertThat(context).hasSingleBean(YcrRpcClientFactory.class);
        });
    }

    @Test
    @DisplayName("用户自定义RpcResponseErrorHandler时应退避默认实现")
    void shouldBackOffWhenCustomErrorHandlerProvided() {
        RpcResponseErrorHandler customHandler = new RpcResponseErrorHandler(new ObjectMapper());
        contextRunner
                .withBean("customRpcResponseErrorHandler", RpcResponseErrorHandler.class, () -> customHandler)
                .run(context -> {
                    assertThat(context).hasSingleBean(RpcResponseErrorHandler.class);
                    assertThat(context.getBean(RpcResponseErrorHandler.class)).isSameAs(customHandler);
                });
    }
}
