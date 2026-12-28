package com.ycr.framework.json.autoconfigure;

import com.ycr.framework.context.autoconfigure.ContextAutoConfiguration;
import com.ycr.framework.core.enums.BaseEnum;
import com.ycr.framework.core.util.SpringContextHolder;
import com.ycr.framework.json.YcrJacksonModule;
import com.ycr.framework.json.util.JsonUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JacksonAutoConfigurationTest {

    private static final long BIG_NUMBER = 9007199254740992L;

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
                    ContextAutoConfiguration.class,
                    JacksonAutoConfiguration.class
            ));

    @AfterEach
    void resetManualObjectMapper() {
        JsonUtils.setObjectMapper(null);
    }

    @Test
    @DisplayName("应使用SpringObjectMapper尊重大数字开关并与注入实例一致")
    void shouldUseSpringObjectMapperConsistentWithInjection() {
        Map<String, Object> sample = Map.of(
                "value", BIG_NUMBER,
                "time", LocalDateTime.of(2026, 12, 27, 8, 30, 0));

        try (ConfigurableApplicationContext context = startBootContext("ycr.json.big-number-to-string=false")) {
            InjectedJsonService injected = context.getBean(InjectedJsonService.class);
            String staticJson = JsonUtils.toJson(sample);
            String injectedJson = injected.serialize(sample);

            assertEquals(injectedJson, staticJson);
            assertTrue(staticJson.contains("\"value\":9007199254740992"));
            assertTrue(staticJson.contains("\"time\":\"2026-12-27 08:30:00\""));
        }
        assertNull(SpringContextHolder.getContext());
    }

    @Test
    @DisplayName("应支持BaseEnum序列化与反序列化")
    void shouldSupportBaseEnumSerializationAndDeserialization() {
        contextRunner.run(context -> {
            ObjectMapper objectMapper = context.getBean(ObjectMapper.class);
            String json = objectMapper.writeValueAsString(new EnumHolder(TestStatus.ENABLED));
            assertEquals("{\"status\":1}", json);

            EnumHolder holder = objectMapper.readValue("{\"status\":1}", EnumHolder.class);
            assertEquals(TestStatus.ENABLED, holder.status);
        });
    }

    @Test
    @DisplayName("双容器交错关闭与重启时JsonUtils应始终跟踪活跃容器且与注入一致")
    void shouldTrackActiveContextAcrossInterleavedCloseAndRestart() {
        Map<String, Object> value = Map.of("value", BIG_NUMBER);
        ConfigurableApplicationContext first = startBootContext("ycr.json.big-number-to-string=false");
        ConfigurableApplicationContext second = null;
        try {
            assertEquals("{\"value\":9007199254740992}", JsonUtils.toJson(value));
            assertEquals(first.getBean(InjectedJsonService.class).serialize(value), JsonUtils.toJson(value));
            JsonUtils.setObjectMapper(first.getBean(ObjectMapper.class));

            second = startBootContext("ycr.json.big-number-to-string=true");
            assertEquals("{\"value\":\"9007199254740992\"}", JsonUtils.toJson(value));
            assertEquals(second.getBean(InjectedJsonService.class).serialize(value), JsonUtils.toJson(value));

            // 先关闭旧容器：不得误清新容器 second
            first.close();
            assertEquals("{\"value\":\"9007199254740992\"}", JsonUtils.toJson(value));
            assertEquals(second.getBean(InjectedJsonService.class).serialize(value), JsonUtils.toJson(value));

            // 再关闭新容器：释放容器引用，回退默认配置
            second.close();
            assertNull(SpringContextHolder.getContext());
            assertEquals("{\"value\":\"9007199254740992\"}", JsonUtils.toJson(value));
        } finally {
            closeQuietly(second);
            closeQuietly(first);
        }

        // 重启新容器：重新按新容器注入配置生效
        try (ConfigurableApplicationContext restarted = startBootContext("ycr.json.big-number-to-string=false")) {
            assertEquals("{\"value\":9007199254740992}", JsonUtils.toJson(value));
            assertEquals(restarted.getBean(InjectedJsonService.class).serialize(value), JsonUtils.toJson(value));
        }
        assertNull(SpringContextHolder.getContext());
    }

    @Test
    @DisplayName("多ObjectMapper候选存在Primary时静态与注入应一致选择Primary")
    void shouldSelectPrimaryObjectMapperConsistentlyWithInjection() {
        Map<String, Object> value = Map.of("value", BIG_NUMBER);
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(PrimaryCandidatesConfig.class)) {
            InjectedJsonService injected = context.getBean(InjectedJsonService.class);
            assertEquals("{\"value\":9007199254740992}", injected.serialize(value));
            assertEquals(injected.serialize(value), JsonUtils.toJson(value));
        }
    }

    @Test
    @DisplayName("多ObjectMapper候选无Primary产生歧义时不得静默回退")
    void shouldPropagateAmbiguityWhenMultipleObjectMappersHaveNoPrimary() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(AmbiguousCandidatesConfig.class)) {
            assertNotNull(context);
            assertThrows(NoUniqueBeanDefinitionException.class,
                    () -> JsonUtils.toJson(Map.of("value", BIG_NUMBER)));
        }
    }

    @Test
    @DisplayName("ObjectMapper创建失败时不得静默回退默认实例")
    void shouldPropagateBeanCreationErrorWithoutSilentFallback() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(BrokenObjectMapperConfig.class)) {
            assertNotNull(context);
            BeanCreationException ex = assertThrows(BeanCreationException.class,
                    () -> JsonUtils.toJson(Map.of("value", BIG_NUMBER)));
            assertTrue(ex.getMostSpecificCause().getMessage().contains("broken-object-mapper"));
        }
    }

    @Test
    @DisplayName("活跃容器确实无ObjectMapper候选时应兼容默认配置")
    void shouldFallbackToDefaultWhenActiveContextHasNoObjectMapper() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(NoObjectMapperConfig.class)) {
            assertNotNull(SpringContextHolder.getContext());
            assertEquals("{\"value\":\"9007199254740992\"}", JsonUtils.toJson(Map.of("value", BIG_NUMBER)));
        }
    }

    @Test
    @DisplayName("手工setObjectMapper仅在无活跃容器时生效且不得污染后续容器")
    void manualObjectMapperShouldWorkWithoutContextAndNotPolluteSubsequentContexts() {
        Map<String, Object> value = Map.of("value", BIG_NUMBER);
        ObjectMapper plainMapper = JsonMapper.builder().build();

        // 无活跃容器时手工设置生效
        assertNull(SpringContextHolder.getContext());
        JsonUtils.setObjectMapper(plainMapper);
        assertEquals("{\"value\":9007199254740992}", JsonUtils.toJson(value));

        // 启动带 ObjectMapper 的容器：必须优先使用容器 Bean，不受先前手工设置污染
        try (ConfigurableApplicationContext withMapper = startBootContext("ycr.json.big-number-to-string=true")) {
            assertEquals("{\"value\":\"9007199254740992\"}", JsonUtils.toJson(value));
            assertEquals(withMapper.getBean(InjectedJsonService.class).serialize(value), JsonUtils.toJson(value));
        }

        // 启动无 ObjectMapper 的容器：兼容默认配置，同样不受容器外手工设置污染
        try (AnnotationConfigApplicationContext withoutMapper =
                     new AnnotationConfigApplicationContext(NoObjectMapperConfig.class)) {
            assertNotNull(withoutMapper);
            assertEquals("{\"value\":\"9007199254740992\"}", JsonUtils.toJson(value));
        }

        // 显式传 null 恢复默认行为
        JsonUtils.setObjectMapper(null);
        assertEquals("{\"value\":\"9007199254740992\"}", JsonUtils.toJson(value));
    }

    private ConfigurableApplicationContext startBootContext(String... properties) {
        String[] allProps = new String[properties.length + 2];
        allProps[0] = "spring.main.register-shutdown-hook=false";
        allProps[1] = "spring.jmx.enabled=false";
        System.arraycopy(properties, 0, allProps, 2, properties.length);
        return new SpringApplicationBuilder(BootJsonTestApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .properties(allProps)
                .run();
    }

    private void closeQuietly(ConfigurableApplicationContext context) {
        if (context != null && context.isActive()) {
            context.close();
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class BootJsonTestApplication {

        @Bean
        InjectedJsonService injectedJsonService(ObjectMapper objectMapper) {
            return new InjectedJsonService(objectMapper);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PrimaryCandidatesConfig {

        @Bean
        SpringContextHolder springContextHolder() {
            return new SpringContextHolder();
        }

        @Bean
        @Primary
        ObjectMapper primaryObjectMapper() {
            return JsonMapper.builder()
                    .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .addModule(new YcrJacksonModule(false))
                    .build();
        }

        @Bean
        ObjectMapper secondaryObjectMapper() {
            return JsonMapper.builder()
                    .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .addModule(new YcrJacksonModule(true))
                    .build();
        }

        @Bean
        InjectedJsonService injectedJsonService(ObjectMapper objectMapper) {
            return new InjectedJsonService(objectMapper);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class AmbiguousCandidatesConfig {

        @Bean
        SpringContextHolder springContextHolder() {
            return new SpringContextHolder();
        }

        @Bean
        ObjectMapper firstObjectMapper() {
            return JsonMapper.builder().build();
        }

        @Bean
        ObjectMapper secondObjectMapper() {
            return JsonMapper.builder().build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class BrokenObjectMapperConfig {

        @Bean
        SpringContextHolder springContextHolder() {
            return new SpringContextHolder();
        }

        @Bean
        @Lazy
        ObjectMapper brokenObjectMapper() {
            throw new IllegalStateException("broken-object-mapper");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class NoObjectMapperConfig {

        @Bean
        SpringContextHolder springContextHolder() {
            return new SpringContextHolder();
        }
    }

    static class InjectedJsonService {

        private final ObjectMapper objectMapper;

        InjectedJsonService(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
        }

        String serialize(Object value) {
            return objectMapper.writeValueAsString(value);
        }
    }

    enum TestStatus implements BaseEnum<Integer> {
        DISABLED(0, "禁用"),
        ENABLED(1, "启用");

        private final Integer value;
        private final String description;

        TestStatus(Integer value, String description) {
            this.value = value;
            this.description = description;
        }

        @Override
        public Integer getValue() {
            return value;
        }

        @Override
        public String getDescription() {
            return description;
        }
    }

    static class EnumHolder {

        public TestStatus status;

        EnumHolder() {
        }

        EnumHolder(TestStatus status) {
            this.status = status;
        }
    }
}
