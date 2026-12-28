package com.ycr.framework.core.util;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Spring 上下文静态持有器。
 *
 * <p>通过 {@link AtomicReference} 保证跨线程可见；容器销毁时仅解绑自身持有的上下文，
 * 避免双容器交错关闭时误清后续新容器，且绝不返回已关闭的容器。</p>
 *
 * @author ycr
 */
public class SpringContextHolder implements ApplicationContextAware, DisposableBean {

    private static final AtomicReference<ApplicationContext> CONTEXT = new AtomicReference<>();

    private volatile ApplicationContext boundContext;

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
        this.boundContext = applicationContext;
        // 显式传入 null（如既有单测清理）时清空全局引用
        CONTEXT.set(applicationContext);
    }

    @Override
    public void destroy() {
        ApplicationContext owned = this.boundContext;
        this.boundContext = null;
        if (owned != null) {
            // 仅解绑自身，避免旧容器关闭误清已启动的新容器
            CONTEXT.compareAndSet(owned, null);
        }
    }

    public static ApplicationContext getContext() {
        ApplicationContext current = CONTEXT.get();
        if (current instanceof ConfigurableApplicationContext configurable && !configurable.isActive()) {
            CONTEXT.compareAndSet(current, null);
            return null;
        }
        return current;
    }

    public static <T> T getBean(Class<T> requiredType) {
        return requireContext().getBean(requiredType);
    }

    public static Object getBean(String name) {
        return requireContext().getBean(name);
    }

    public static <T> T getBean(String name, Class<T> requiredType) {
        return requireContext().getBean(name, requiredType);
    }

    private static ApplicationContext requireContext() {
        ApplicationContext current = getContext();
        if (current == null) {
            throw new IllegalStateException("Spring ApplicationContext 尚未初始化");
        }
        return current;
    }
}
