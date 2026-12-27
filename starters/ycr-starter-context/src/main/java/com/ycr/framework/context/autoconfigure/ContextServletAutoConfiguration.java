package com.ycr.framework.context.autoconfigure;

import com.ycr.framework.context.filter.ContextAuthFailureHandler;
import com.ycr.framework.context.filter.ContextFilter;
import com.ycr.framework.context.filter.ContextResolutionErrorHandler;
import com.ycr.framework.context.filter.DefaultContextAuthFailureHandler;
import com.ycr.framework.context.resolver.UserContextResolver;
import com.ycr.framework.context.resolver.UserContextResolverChain;
import com.ycr.framework.context.servlet.ServletContextBinder;
import jakarta.servlet.Filter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

import java.util.List;

/**
 * Servlet 请求上下文过滤器自动配置。
 *
 * @author ycr
 */
@AutoConfiguration(after = ContextAutoConfiguration.class)
@ConditionalOnClass(Filter.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ContextServletAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public UserContextResolverChain userContextResolverChain(List<UserContextResolver> resolvers) {
        return new UserContextResolverChain(resolvers);
    }

    @Bean
    @ConditionalOnMissingBean
    public ServletContextBinder servletContextBinder() {
        return new ServletContextBinder();
    }

    @Bean
    @ConditionalOnMissingBean
    public ContextAuthFailureHandler contextAuthFailureHandler() {
        return new DefaultContextAuthFailureHandler();
    }

    /**
     * 注册上下文过滤器。
     *
     * <p>排序置于外层并预留余量，确保身份清理覆盖整个请求处理链。</p>
     */
    @Bean
    @ConditionalOnMissingBean(name = "contextFilterRegistration")
    public FilterRegistrationBean<ContextFilter> contextFilterRegistration(
            UserContextResolverChain resolverChain,
            ServletContextBinder contextBinder,
            ContextAuthFailureHandler failureHandler,
            ObjectProvider<ContextResolutionErrorHandler> resolutionErrorHandlerProvider) {
        FilterRegistrationBean<ContextFilter> registration = new FilterRegistrationBean<>(
                new ContextFilter(resolverChain, contextBinder, failureHandler,
                        resolutionErrorHandlerProvider.getIfAvailable()));
        registration.addUrlPatterns("/*");
        registration.setName("ycrContextFilter");
        registration.setOrder(ContextFilter.DEFAULT_ORDER);
        return registration;
    }
}
