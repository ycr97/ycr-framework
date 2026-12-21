package com.ycr.framework.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 ycr-core 作为纯 Java 内核，不引入 Spring 或 Servlet 编译依赖。
 *
 * @author ycr
 */
class CorePurityTest {

    @Test
    @DisplayName("ycr-core 类路径不应包含 Spring 或 Servlet API")
    void shouldNotDependOnSpringOrServlet() {
        assertThat(isClassPresent("org.springframework.context.ApplicationContext")).isFalse();
        assertThat(isClassPresent("org.springframework.web.context.request.RequestContextHolder")).isFalse();
        assertThat(isClassPresent("jakarta.servlet.http.HttpServletRequest")).isFalse();
    }

    private boolean isClassPresent(String className) {
        try {
            Class.forName(className, false, getClass().getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
