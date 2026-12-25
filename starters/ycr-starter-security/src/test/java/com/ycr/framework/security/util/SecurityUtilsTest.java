package com.ycr.framework.security.util;

import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.core.util.SpringContextHolder;
import com.ycr.framework.security.checker.PermissionChecker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.context.ApplicationContext;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SecurityUtils 测试。
 */
class SecurityUtilsTest {

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        new SpringContextHolder().setApplicationContext(null);
    }

    @Test
    @DisplayName("登录态与用户ID转发")
    void shouldForwardLoginAndUserId() {
        UserContext userContext = new UserContext();
        userContext.setUserId(1001L);
        UserContextHolder.set(userContext);

        assertTrue(SecurityUtils.isLogin());
        assertEquals(1001L, SecurityUtils.getUserId());
        assertNull(SecurityUtils.getTokenValue());
    }

    @Test
    @DisplayName("角色判定转发")
    void shouldForwardRoleChecks() {
        UserContext userContext = new UserContext();
        userContext.setRoles(Set.of("admin"));
        UserContextHolder.set(userContext);

        assertTrue(SecurityUtils.hasRole("admin"));
        assertTrue(SecurityUtils.hasRoleOr("admin", "user"));
        assertFalse(SecurityUtils.hasRoleAnd("admin", "user"));
        assertEquals(List.of("admin"), SecurityUtils.getRoleList());
    }

    @Test
    @DisplayName("权限判定转发")
    void shouldForwardPermissionChecks() {
        UserContext userContext = new UserContext();
        userContext.setPermissions(Set.of("user:add"));
        UserContextHolder.set(userContext);

        assertTrue(SecurityUtils.hasPermission("user:add"));
        assertTrue(SecurityUtils.hasPermissionOr("user:add", "user:edit"));
        assertFalse(SecurityUtils.hasPermissionAnd("user:add", "user:edit"));
        assertEquals(List.of("user:add"), SecurityUtils.getPermissionList());
    }

    @Test
    @DisplayName("已登录且Spring容器存在时应委托同一PermissionChecker且缺失时不得降级")
    void shouldDelegateToSpringPermissionCheckerAndFailWhenMissing() {
        UserContext userContext = new UserContext();
        userContext.setUserId(2001L);
        UserContextHolder.set(userContext);

        ApplicationContext context = mock(ApplicationContext.class);
        when(context.getBean(PermissionChecker.class))
                .thenThrow(new NoSuchBeanDefinitionException(PermissionChecker.class));
        new SpringContextHolder().setApplicationContext(context);

        assertThrows(NoSuchBeanDefinitionException.class,
                () -> SecurityUtils.hasPermission("payment:refund"));
        assertThrows(NoSuchBeanDefinitionException.class,
                () -> SecurityUtils.hasRole("ADMIN"));
    }

    @Test
    @DisplayName("匿名身份即使自定义PermissionChecker恒返回true也必须全部拒绝")
    void anonymousUserShouldBeDeniedEvenWhenCustomCheckerAllowsAll() {
        // 1. 匿名 + 默认实现
        assertFalse(SecurityUtils.hasPermission("user:add"));
        assertFalse(SecurityUtils.hasPermissionOr("user:add", "user:edit"));
        assertFalse(SecurityUtils.hasPermissionAnd("user:add", "user:edit"));
        assertFalse(SecurityUtils.hasRole("ADMIN"));
        assertFalse(SecurityUtils.hasRoleOr("ADMIN", "USER"));
        assertFalse(SecurityUtils.hasRoleAnd("ADMIN", "USER"));

        // 2. 匿名 + 自定义实现恒返回 true -> 依然全部拒绝
        PermissionChecker alwaysAllowChecker = new PermissionChecker() {
            @Override
            public boolean hasPermission(String permission) {
                return true;
            }

            @Override
            public boolean hasAnyPermission(java.util.Collection<String> permissions) {
                return true;
            }

            @Override
            public boolean hasRole(String role) {
                return true;
            }

            @Override
            public boolean hasAnyRole(java.util.Collection<String> roles) {
                return true;
            }
        };
        ApplicationContext context = mock(ApplicationContext.class);
        when(context.getBean(PermissionChecker.class)).thenReturn(alwaysAllowChecker);
        new SpringContextHolder().setApplicationContext(context);

        assertFalse(SecurityUtils.hasPermission("user:add"));
        assertFalse(SecurityUtils.hasPermissionOr("user:add", "user:edit"));
        assertFalse(SecurityUtils.hasPermissionAnd("user:add", "user:edit"));
        assertFalse(SecurityUtils.hasRole("ADMIN"));
        assertFalse(SecurityUtils.hasRoleOr("ADMIN", "USER"));
        assertFalse(SecurityUtils.hasRoleAnd("ADMIN", "USER"));

        // 3. 已登录 + 自定义实现 -> 正常委托自定义 PermissionChecker
        UserContext loggedIn = new UserContext();
        loggedIn.setUserId(2002L);
        UserContextHolder.set(loggedIn);

        assertTrue(SecurityUtils.hasPermission("user:add"));
        assertTrue(SecurityUtils.hasPermissionOr("user:add", "user:edit"));
        assertTrue(SecurityUtils.hasPermissionAnd("user:add", "user:edit"));
        assertTrue(SecurityUtils.hasRole("ADMIN"));
        assertTrue(SecurityUtils.hasRoleOr("ADMIN", "USER"));
        assertTrue(SecurityUtils.hasRoleAnd("ADMIN", "USER"));
    }
}
