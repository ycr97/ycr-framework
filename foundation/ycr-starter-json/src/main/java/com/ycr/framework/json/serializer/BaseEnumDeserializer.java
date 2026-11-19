package com.ycr.framework.json.serializer;

import com.ycr.framework.core.enums.BaseEnum;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;

import java.util.Objects;

public class BaseEnumDeserializer extends ValueDeserializer<BaseEnum<?>> {

    private final Class<? extends BaseEnum<?>> enumClass;

    public BaseEnumDeserializer() {
        this(null);
    }

    public BaseEnumDeserializer(Class<? extends BaseEnum<?>> enumClass) {
        this.enumClass = enumClass;
    }

    @Override
    public BaseEnum<?> deserialize(JsonParser p, DeserializationContext ctxt) {
        if (p.currentToken() == null) {
            p.nextToken();
        }
        if (p.currentToken() == null || p.currentToken() == JsonToken.VALUE_NULL) {
            return null;
        }
        if (enumClass == null) {
            return ctxt.reportInputMismatch(this, "BaseEnumDeserializer requires a target enum type");
        }

        JsonNode treeNode = ctxt.readTree(p);

        for (BaseEnum<?> enumConstant : enumClass.getEnumConstants()) {
            Object enumValue = enumConstant.getValue();
            Object candidate = convertValue(ctxt, treeNode, enumValue);
            if (Objects.equals(enumValue, candidate)) {
                return enumConstant;
            }
        }

        return ctxt.reportInputMismatch(enumClass, "Cannot deserialize value %s to enum %s",
                treeNode, enumClass.getName());
    }

    @Override
    public ValueDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property)
            throws DatabindException {
        if (enumClass != null) {
            return this;
        }

        Class<?> rawClass = null;
        if (property != null && property.getType() != null) {
            rawClass = property.getType().getRawClass();
        } else if (ctxt.getContextualType() != null) {
            rawClass = ctxt.getContextualType().getRawClass();
        }

        if (rawClass != null && BaseEnum.class.isAssignableFrom(rawClass) && Enum.class.isAssignableFrom(rawClass)) {
            @SuppressWarnings("unchecked")
            Class<? extends BaseEnum<?>> targetClass = (Class<? extends BaseEnum<?>>) rawClass;
            return new BaseEnumDeserializer(targetClass);
        }

        return this;
    }

    private Object convertValue(DeserializationContext ctxt, JsonNode treeNode, Object enumValue) {
        if (enumValue == null) {
            return null;
        }
        try {
            return ctxt.readTreeAsValue(treeNode, enumValue.getClass());
        } catch (DatabindException ex) {
            return null;
        }
    }
}
