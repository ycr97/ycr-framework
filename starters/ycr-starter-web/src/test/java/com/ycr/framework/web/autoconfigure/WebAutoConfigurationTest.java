package com.ycr.framework.web.autoconfigure;

import com.ycr.framework.core.model.R;
import com.ycr.framework.web.handler.GlobalExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.LocaleResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WebAutoConfiguration 自动配置测试：验证仅装配异常处理、默认无全局包装及退役键迁移校验。
 *
 * @author ycr
 */
class WebAutoConfigurationTest {

    private final WebApplicationContextRunner webRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WebAutoConfiguration.class));

    @Test
    @DisplayName("Web环境默认仅装配全局异常处理器且不包装普通响应")
    void shouldRegisterOnlyGlobalExceptionHandlerWithoutResponseWrapping() {
        webRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(GlobalExceptionHandler.class);
            assertThat(context).doesNotHaveBean(ResponseBodyAdvice.class);
            assertThat(context).doesNotHaveBean(WebMvcConfigurer.class);
            assertThat(context).doesNotHaveBean(LocaleResolver.class);
            assertThat(context).doesNotHaveBean(FilterRegistrationBean.class);

            Object[] advices = context.getBeansWithAnnotation(RestControllerAdvice.class).values().toArray();
            assertThat(advices).containsExactly(context.getBean(GlobalExceptionHandler.class));

            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                    .setControllerAdvice(advices)
                    .build();
            mockMvc.perform(get("/probe/raw"))
                    .andExpect(status().isOk())
                    .andExpect(content().string("SUCCESS"));
            mockMvc.perform(get("/probe/file"))
                    .andExpect(status().isOk())
                    .andExpect(content().bytes(new byte[]{0, -1, 42}));
            mockMvc.perform(get("/probe/wrapped"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value("200"))
                    .andExpect(jsonPath("$.data").value("hello"));
        });
    }

    @ParameterizedTest
    @CsvSource({
            "ycr.web.response.enabled, R<T>",
            "ycr.web.cors.enabled, WebMvcConfigurer",
            "ycr.protect.xss.enabled, Bean Validation",
            "ycr.i18n.enabled, MessageSource"
    })
    @DisplayName("显式启用已退役Web配置键时必须启动失败并给出迁移提示")
    void shouldFailFastWhenRetiredWebToggleIsExplicitlyEnabled(String propertyKey, String expectedHint) {
        webRunner.withPropertyValues(propertyKey + "=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(propertyKey)
                            .hasMessageContaining(expectedHint);
                });
    }

    @Test
    @DisplayName("已退役Web配置键显式为false且附带旧子属性时不应报错")
    void shouldAllowRetiredWebTogglesWhenExplicitlyFalseWithLegacySubProperties() {
        webRunner.withPropertyValues(
                        "ycr.web.response.enabled=false",
                        "ycr.web.response.exclude-paths[0]=/api/raw/**",
                        "ycr.web.cors.enabled=false",
                        "ycr.web.cors.allowed-origins[0]=https://example.com",
                        "ycr.protect.xss.enabled=false",
                        "ycr.protect.xss.mode=CLEAN",
                        "ycr.i18n.enabled=false",
                        "ycr.i18n.default-locale=en_US")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(GlobalExceptionHandler.class);
                    assertThat(context).doesNotHaveBean(ResponseBodyAdvice.class);
                });
    }

    @Test
    @DisplayName("自定义GlobalExceptionHandler应覆盖默认实现")
    void customGlobalExceptionHandlerShouldBackOffDefault() {
        GlobalExceptionHandler custom = new GlobalExceptionHandler();
        webRunner.withBean(GlobalExceptionHandler.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(GlobalExceptionHandler.class);
                    assertThat(context.getBean(GlobalExceptionHandler.class)).isSameAs(custom);
                });
    }

    @RestController
    static class ProbeController {

        @GetMapping("/probe/raw")
        String raw() {
            return "SUCCESS";
        }

        @GetMapping("/probe/wrapped")
        R<String> wrapped() {
            return R.ok("hello");
        }

        @GetMapping(value = "/probe/file", produces = "application/octet-stream")
        byte[] file() {
            return new byte[]{0, -1, 42};
        }
    }
}
