package com.ycr.framework.json.autoconfigure;

import com.ycr.framework.json.YcrJacksonModule;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@AutoConfiguration("ycrFrameworkJacksonAutoConfiguration")
@EnableConfigurationProperties(JacksonExtensionProperties.class)
public class JacksonAutoConfiguration {

    @Bean
    public YcrJacksonModule ycrJacksonModule(JacksonExtensionProperties properties) {
        return new YcrJacksonModule(properties.isBigNumberToString());
    }
}
