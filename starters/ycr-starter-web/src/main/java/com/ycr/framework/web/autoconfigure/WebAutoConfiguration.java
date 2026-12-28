package com.ycr.framework.web.autoconfigure;

import com.ycr.framework.web.handler.GlobalExceptionHandler;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Web 模块自动配置。
 *
 * <p>仅装配全局异常处理，并对显式设为 {@code true} 的已退役 Web 能力开关执行启动快速失败。</p>
 *
 * @author ycr
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class WebAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public GlobalExceptionHandler globalExceptionHandler() {
        return new GlobalExceptionHandler();
    }

    /**
     * 仅对显式配置为 true 的退役键报错，不绑定整套旧属性，false 或未配置不报错。
     */
    @Bean
    public InitializingBean webRetiredConfigMigrationValidator(Environment environment) {
        return () -> {
            Binder binder = Binder.get(environment);
            rejectEnabled(binder, "ycr.web.response.enabled", "请显式返回 R<T>，协议回调保留原始响应");
            rejectEnabled(binder, "ycr.web.cors.enabled", "请在应用中通过 WebMvcConfigurer 配置跨域");
            rejectEnabled(binder, "ycr.protect.xss.enabled", "请按场景使用 Bean Validation、富文本清洗与输出编码");
            rejectEnabled(binder, "ycr.i18n.enabled", "请使用 Spring MessageSource 和 LocaleResolver");
        };
    }

    private static void rejectEnabled(Binder binder, String key, String hint) {
        if (binder.bind(key, Boolean.class).orElse(false)) {
            throw new IllegalStateException(key + "=true 已不再支持，" + hint);
        }
    }
}
