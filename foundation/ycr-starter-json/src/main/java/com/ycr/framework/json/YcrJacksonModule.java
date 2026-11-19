package com.ycr.framework.json;

import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ext.javatime.deser.LocalDateDeserializer;
import tools.jackson.databind.ext.javatime.deser.LocalDateTimeDeserializer;
import tools.jackson.databind.ext.javatime.deser.LocalTimeDeserializer;
import tools.jackson.databind.ext.javatime.ser.LocalDateSerializer;
import tools.jackson.databind.ext.javatime.ser.LocalDateTimeSerializer;
import tools.jackson.databind.ext.javatime.ser.LocalTimeSerializer;
import com.ycr.framework.core.enums.BaseEnum;
import com.ycr.framework.json.serializer.BaseEnumDeserializer;
import com.ycr.framework.json.serializer.BaseEnumSerializer;
import com.ycr.framework.json.serializer.BigNumberSerializer;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

public class YcrJacksonModule extends SimpleModule {

    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");

    @SuppressWarnings({"rawtypes", "unchecked"})
    public YcrJacksonModule(boolean bigNumberToString) {
        super("ycr-json");
        addSerializer(LocalDateTime.class, new LocalDateTimeSerializer(DATE_TIME_FORMATTER));
        addSerializer(LocalDate.class, new LocalDateSerializer(DATE_FORMATTER));
        addSerializer(LocalTime.class, new LocalTimeSerializer(TIME_FORMATTER));
        addDeserializer(LocalDateTime.class, new LocalDateTimeDeserializer(DATE_TIME_FORMATTER));
        addDeserializer(LocalDate.class, new LocalDateDeserializer(DATE_FORMATTER));
        addDeserializer(LocalTime.class, new LocalTimeDeserializer(TIME_FORMATTER));

        addSerializer(BaseEnum.class, (ValueSerializer) BaseEnumSerializer.INSTANCE);
        setDeserializerModifier(new ValueDeserializerModifier() {
            @Override
            public ValueDeserializer<?> modifyEnumDeserializer(DeserializationConfig config,
                                                                JavaType type,
                                                                BeanDescription.Supplier beanDesc,
                                                                ValueDeserializer<?> deserializer) {
                Class<?> rawClass = type.getRawClass();
                if (BaseEnum.class.isAssignableFrom(rawClass)) {
                    return new BaseEnumDeserializer((Class<? extends BaseEnum<?>>) rawClass);
                }
                return deserializer;
            }
        });
        if (bigNumberToString) {
            addSerializer(Long.class, BigNumberSerializer.INSTANCE);
            addSerializer(Long.TYPE, BigNumberSerializer.INSTANCE);
            addSerializer(BigInteger.class, BigNumberSerializer.INSTANCE);
        }
    }
}
