package com.ycr.framework.security.autoconfigure;

import com.ycr.framework.security.properties.SecurityProperties;
import com.ycr.framework.security.web.SecurityAuthenticationInterceptor;
import com.ycr.framework.security.web.SecuritySessionValidator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 统一 Spring MVC 路由入口保护自动配置（Level 2 显式开启）。
 *
 * <p>默认关闭；仅当显式配置 {@code ycr.security.route-protection-enabled=true} 时注册
 * {@link SecurityAuthenticationInterceptor}，按 {@code ycr.security.permit-paths} 放行公开路径。</p>
 *
 * @author ycr
 */
@AutoConfiguration(after = SecurityAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({HandlerInterceptor.class, WebMvcConfigurer.class})
@ConditionalOnProperty(prefix = "ycr.security", name = "route-protection-enabled", havingValue = "true")
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityWebAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public SecurityAuthenticationInterceptor securityAuthenticationInterceptor(
            ObjectProvider<SecuritySessionValidator> sessionValidators) {
        return new SecurityAuthenticationInterceptor(sessionValidators.orderedStream().toList());
    }

    @Bean
    public WebMvcConfigurer securityRouteProtectionWebMvcConfigurer(
            SecurityAuthenticationInterceptor interceptor,
            SecurityProperties properties) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor)
                        .addPathPatterns("/**")
                        .excludePathPatterns(properties.getPermitPaths())
                        .order(interceptor.getOrder());
            }
        };
    }
}
