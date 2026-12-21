package com.ycr.framework.json.serializer;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BigNumberSerializerTest {

    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        SimpleModule module = new SimpleModule();
        module.addSerializer(Long.class, BigNumberSerializer.INSTANCE);
        module.addSerializer(Long.TYPE, BigNumberSerializer.INSTANCE);
        objectMapper = JsonMapper.builder().addModule(module).build();
    }

    @Test
    @DisplayName("超过JS安全整数的Long应序列化为字符串")
    void shouldMatchExpectedBehavior001() throws JacksonException {
        Long value = 9007199254740992L;
        String json = objectMapper.writeValueAsString(value);
        assertEquals("\"9007199254740992\"", json);
    }

    @Test
    @DisplayName("安全范围内的Long应保持数字格式")
    void shouldMatchExpectedBehavior002() throws JacksonException {
        Long value = 12345L;
        String json = objectMapper.writeValueAsString(value);
        assertEquals("12345", json);
    }

    @Test
    @DisplayName("null值应序列化为null")
    void shouldMatchExpectedBehavior003() throws JacksonException {
        String json = objectMapper.writeValueAsString(null);
        assertEquals("null", json);
    }
}
