package com.ycr.framework.json.util;

import com.ycr.framework.core.util.SpringContextHolder;
import com.ycr.framework.json.YcrJacksonModule;
import org.springframework.beans.BeansException;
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

    private static volatile ObjectMapper objectMapper = DEFAULT_OBJECT_MAPPER;

    private JsonUtils() {
    }

    public static void setObjectMapper(ObjectMapper objectMapper) {
        JsonUtils.objectMapper = objectMapper;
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
        ObjectMapper current = objectMapper;
        var context = SpringContextHolder.getContext();
        if (current != DEFAULT_OBJECT_MAPPER || context == null
                || (context instanceof ConfigurableApplicationContext configurable && !configurable.isActive())) {
            return current;
        }
        try {
            return context.getBean(ObjectMapper.class);
        } catch (BeansException ex) {
            return current;
        }
    }
}
