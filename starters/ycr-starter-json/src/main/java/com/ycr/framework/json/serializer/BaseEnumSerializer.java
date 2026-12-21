package com.ycr.framework.json.serializer;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.SerializationContext;
import com.ycr.framework.core.enums.BaseEnum;


public class BaseEnumSerializer extends ValueSerializer<BaseEnum<?>> {

    public static final BaseEnumSerializer INSTANCE = new BaseEnumSerializer();

    @Override
    public void serialize(BaseEnum<?> value, JsonGenerator gen, SerializationContext serializers) {
        if (value == null) {
            gen.writeNull();
            return;
        }
        serializers.writeValue(gen, value.getValue());
    }
}
