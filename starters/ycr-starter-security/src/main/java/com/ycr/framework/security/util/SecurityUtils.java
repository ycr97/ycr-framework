package com.ycr.framework.security.util;

import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.core.util.SpringContextHolder;
import com.ycr.framework.security.checker.ContextPermissionChecker;
import com.ycr.framework.security.checker.PermissionChecker;
import org.springframework.http.HttpHeaders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * 安全工具类
 *
 * <p>基于 YCR 用户上下文和 {@link PermissionChecker} 提供登录态、角色、权限的判定方法，
 * 与 {@code @Require*} 注解共享同一 {@link PermissionChecker} Bean，保证编程式与声明式判定一致。</p>
 *
 * @author ycr
 */
public final class SecurityUtils {

    private SecurityUtils() {
    }

    /**
     * 判断当前是否已登录
     */
    public static boolean isLogin() {
        return UserContextHolder.get() != null;
    }

    /**
     * 获取当前登录用户ID
     */
    public static Long getUserId() {
        return UserContextHolder.getUserId();
    }

    /**
     * 获取当前请求的 Authorization 原始值（非 Servlet/Web 环境安全返回 {@code null}）
     */
    public static String getTokenValue() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                return attrs.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
            }
        } catch (NoClassDefFoundError ignored) {
            // 非 Web 环境忽略
        }
        return null;
    }

    /**
     * 检查是否有指定权限（未登录时恒返回 {@code false}，与 {@code @RequirePermission} 保持一致）
     */
    public static boolean hasPermission(String permission) {
        return evaluateAuthenticated(checker -> checker.hasPermission(permission));
    }

    /**
     * 是否拥有以下任一权限（未登录时恒返回 {@code false}，与 {@code @RequireAnyPermission} 保持一致）
     */
    public static boolean hasPermissionOr(String... permissions) {
        return evaluateAuthenticated(checker -> checker.hasAnyPermission(List.of(permissions)));
    }

    /**
     * 是否同时拥有以下全部权限（未登录时恒返回 {@code false}）
     */
    public static boolean hasPermissionAnd(String... permissions) {
        return evaluateAuthenticated(checker -> allMatch(List.of(permissions), checker::hasPermission));
    }

    /**
     * 检查是否有指定角色（未登录时恒返回 {@code false}，与 {@code @RequireRole} 保持一致）
     */
    public static boolean hasRole(String role) {
        return evaluateAuthenticated(checker -> checker.hasRole(role));
    }

    /**
     * 是否拥有以下任一角色（未登录时恒返回 {@code false}，与 {@code @RequireAnyRole} 保持一致）
     */
    public static boolean hasRoleOr(String... roles) {
        return evaluateAuthenticated(checker -> checker.hasAnyRole(List.of(roles)));
    }

    /**
     * 是否同时拥有以下全部角色（未登录时恒返回 {@code false}）
     */
    public static boolean hasRoleAnd(String... roles) {
        return evaluateAuthenticated(checker -> allMatch(List.of(roles), checker::hasRole));
    }

    /**
     * 获取当前登录用户的角色列表
     */
    public static List<String> getRoleList() {
        UserContext userContext = UserContextHolder.get();
        return toList(userContext == null ? Set.of() : userContext.getRoles());
    }

    /**
     * 获取当前登录用户的权限列表
     */
    public static List<String> getPermissionList() {
        UserContext userContext = UserContextHolder.get();
        return toList(userContext == null ? Set.of() : userContext.getPermissions());
    }

    private static boolean evaluateAuthenticated(java.util.function.Predicate<PermissionChecker> evaluation) {
        if (!isLogin()) {
            return false;
        }
        return evaluation.test(checker());
    }

    private static PermissionChecker checker() {
        if (SpringContextHolder.getContext() == null) {
            return new ContextPermissionChecker();
        }
        return SpringContextHolder.getBean(PermissionChecker.class);
    }

    private static boolean allMatch(Collection<String> values, java.util.function.Predicate<String> predicate) {
        return values != null && !values.isEmpty() && values.stream().allMatch(predicate);
    }

    private static List<String> toList(Set<String> values) {
        return values == null ? List.of() : new ArrayList<>(values);
    }
}
