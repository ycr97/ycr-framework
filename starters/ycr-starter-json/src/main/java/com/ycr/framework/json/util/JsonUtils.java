package com.ycr.framework.json.util;

import com.ycr.framework.core.util.SpringContextHolder;
import com.ycr.framework.json.YcrJacksonModule;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

public final class JsonUtils {

    private static final ObjectMapper DEFAULT_OBJECT_MAPPER = JsonMapper.builder()
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
            .addModule(new YcrJacksonModule(true))
            .build();

    /** 仅在无活跃 Spring 容器时使用的手工回退实例，绝不污染后续容器。 */
    private static volatile ObjectMapper manualObjectMapper;

    private JsonUtils() {
    }

    /**
     * 仅在无容器时设置独立使用的 Mapper。容器内不缓存传入的 Bean，传入 null 可随时清除。
     */
    public static void setObjectMapper(ObjectMapper objectMapper) {
        if (objectMapper == null || SpringContextHolder.getContext() == null) {
            JsonUtils.manualObjectMapper = objectMapper;
        }
    }

    public static String toJson(Object value) {
        try {
            return getObjectMapper().writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Failed to serialize object to JSON", ex);
        }
    }

    public static <T> T fromJson(String json, Class<T> clazz) {
        try {
            return getObjectMapper().readValue(json, clazz);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Failed to deserialize JSON", ex);
        }
    }

    public static <T> T fromJson(String json, TypeReference<T> typeReference) {
        try {
            return getObjectMapper().readValue(json, typeReference);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Failed to deserialize JSON", ex);
        }
    }

    private static ObjectMapper getObjectMapper() {
        ApplicationContext context = SpringContextHolder.getContext();
        if (context != null) {
            ObjectMapper springMapper = resolveFromContext(context);
            return springMapper != null ? springMapper : DEFAULT_OBJECT_MAPPER;
        }
        ObjectMapper manual = manualObjectMapper;
        return manual != null ? manual : DEFAULT_OBJECT_MAPPER;
    }

    private static ObjectMapper resolveFromContext(ApplicationContext context) {
        try {
            // 按 Spring 注入语义解析：遵循 @Primary/@Fallback，多候选歧义及创建错误直接抛出，仅无候选时返回 null
            ObjectProvider<ObjectMapper> provider = context.getBeanProvider(ObjectMapper.class);
            return provider.getIfAvailable();
        } catch (IllegalStateException ex) {
            if (context instanceof ConfigurableApplicationContext configurable && !configurable.isActive()) {
                return null;
            }
            throw ex;
        }
    }
}
