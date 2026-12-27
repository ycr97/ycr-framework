package com.ycr.framework.security.aspect;

import com.ycr.framework.context.constant.YcrAspectOrder;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.security.annotation.RequireAnyPermission;
import com.ycr.framework.security.annotation.RequireAnyRole;
import com.ycr.framework.security.annotation.RequireLogin;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.annotation.RequireRole;
import com.ycr.framework.security.checker.PermissionChecker;
import com.ycr.framework.security.exception.AuthException;
import com.ycr.framework.security.exception.ForbiddenException;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.StaticMethodMatcherPointcutAdvisor;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.util.ClassUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * YCR 唯一方法授权切面（V1.1.1 决策 01/10，统一 AOP 顺序 300）。
 *
 * <p>基于 Spring 原生 {@link StaticMethodMatcherPointcutAdvisor} 实现，
 * 精确匹配声明了任意 {@code @Require*} 注解的类、父类、接口及对应方法，
 * 不对无关 Bean 无差别创建代理，同时在 JDK 动态代理与 CGLIB 类代理下保持完全一致的授权语义：</p>
 * <ul>
 *     <li>类级、接口级与方法级约束<strong>全部叠加</strong>，同类型不同值约束亦逐层收集，不存在覆盖或短路；</li>
 *     <li>每个 {@code @RequireAnyRole}/{@code @RequireAnyPermission} 各自独立判定（内部 OR，不同约束之间 AND）；</li>
 *     <li>授权全部通过后，若本次调用声明了权限码约束，则建立栈式 {@link AuthorizedOperationContext} 并在 {@code finally} 弹出恢复；
 *     仅声明登录或角色约束时保留外层已有操作依据；</li>
 *     <li>授权失败立即抛出 {@link AuthException} / {@link ForbiddenException}，不进入业务方法，不建立操作依据。</li>
 * </ul>
 *
 * @author ycr
 */
@Order(YcrAspectOrder.AUTHORIZE)
public class AuthorizeAspect extends StaticMethodMatcherPointcutAdvisor {

    private static final List<Class<? extends Annotation>> REQUIRE_ANNOTATIONS = List.of(
            RequireLogin.class,
            RequireRole.class,
            RequireAnyRole.class,
            RequirePermission.class,
            RequireAnyPermission.class
    );

    private final transient Supplier<PermissionChecker> permissionCheckerSupplier;

    public AuthorizeAspect(PermissionChecker permissionChecker) {
        this(() -> Objects.requireNonNull(permissionChecker, "permissionChecker must not be null"));
    }

    public AuthorizeAspect(Supplier<PermissionChecker> permissionCheckerSupplier) {
        this.permissionCheckerSupplier = Objects.requireNonNull(
                permissionCheckerSupplier, "permissionCheckerSupplier must not be null");
        setOrder(YcrAspectOrder.AUTHORIZE);
        setAdvice((MethodInterceptor) this::invoke);
    }

    @Override
    public boolean matches(Method method, Class<?> targetClass) {
        if (method.getDeclaringClass() == Object.class
                || Modifier.isStatic(method.getModifiers())
                || method.isSynthetic()
                || method.isBridge()) {
            return false;
        }
        Class<?> userClass = resolveUserClass(targetClass, method);
        if (isIgnoredInfrastructureClass(userClass)) {
            return false;
        }
        List<AnnotatedElement> elements = collectAnnotatedElements(userClass, method);
        for (AnnotatedElement element : elements) {
            for (Class<? extends Annotation> annotationType : REQUIRE_ANNOTATIONS) {
                if (AnnotatedElementUtils.getMergedAnnotation(element, annotationType) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private Object invoke(MethodInvocation invocation) throws Throwable {
        Method rawMethod = invocation.getMethod();
        Class<?> targetClass = invocation.getThis() != null
                ? ClassUtils.getUserClass(invocation.getThis().getClass())
                : ClassUtils.getUserClass(rawMethod.getDeclaringClass());
        List<AnnotatedElement> elements = collectAnnotatedElements(targetClass, rawMethod);

        boolean requireLogin = hasAny(elements, RequireLogin.class);
        List<RequireRole> roles = findAll(elements, RequireRole.class);
        List<RequireAnyRole> anyRoles = findAll(elements, RequireAnyRole.class);
        List<RequirePermission> permissions = findAll(elements, RequirePermission.class);
        List<RequireAnyPermission> anyPermissions = findAll(elements, RequireAnyPermission.class);

        if (requireLogin || !roles.isEmpty() || !anyRoles.isEmpty()
                || !permissions.isEmpty() || !anyPermissions.isEmpty()) {
            requireAuthenticated();
        }

        Set<String> grantedPermissions = Set.of();
        if (!roles.isEmpty() || !anyRoles.isEmpty() || !permissions.isEmpty() || !anyPermissions.isEmpty()) {
            PermissionChecker checker = permissionCheckerSupplier.get();
            checkRoles(checker, roles, anyRoles);
            grantedPermissions = checkPermissions(checker, permissions, anyPermissions);
        }

        AuthorizedOperationContext operationContext = resolveOperationContext(
                permissions, anyPermissions, grantedPermissions);
        if (operationContext == null) {
            return invocation.proceed();
        }

        Method specificMethod = AopUtils.getMostSpecificMethod(rawMethod, targetClass);
        AuthorizedOperationContextHolder.push(operationContext, specificMethod);
        try {
            return invocation.proceed();
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
    }

    private Class<?> resolveUserClass(Class<?> targetClass, Method method) {
        Class<?> base = targetClass != null ? targetClass : method.getDeclaringClass();
        return ClassUtils.getUserClass(base);
    }

    private boolean isIgnoredInfrastructureClass(Class<?> clazz) {
        if (clazz == null || clazz == Object.class || AuthorizeAspect.class.isAssignableFrom(clazz)) {
            return true;
        }
        String name = clazz.getName();
        return name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("jakarta.")
                || name.startsWith("org.springframework.");
    }

    /**
     * 按“目标类 → 父类链 → 接口及父接口链”的确定性顺序收集全部类型与同名同参方法，
     * 保证 JDK 动态代理与 CGLIB 类代理下接口、父类与实现类的全部 {@code @Require*} 约束都被完整采集。
     */
    private List<AnnotatedElement> collectAnnotatedElements(Class<?> targetClass, Method rawMethod) {
        Method specificMethod = AopUtils.getMostSpecificMethod(rawMethod, targetClass);
        Set<Class<?>> types = collectTypeHierarchy(targetClass, rawMethod.getDeclaringClass());
        Set<Method> methods = collectMethodHierarchy(types, specificMethod, rawMethod);

        List<AnnotatedElement> elements = new ArrayList<>(types.size() + methods.size());
        elements.addAll(types);
        elements.addAll(methods);
        return elements;
    }

    private Set<Class<?>> collectTypeHierarchy(Class<?> targetClass, Class<?> declaringClass) {
        Set<Class<?>> visited = new LinkedHashSet<>();
        Deque<Class<?>> queue = new ArrayDeque<>();
        queue.add(targetClass);
        if (declaringClass != null && declaringClass != targetClass) {
            queue.add(declaringClass);
        }
        while (!queue.isEmpty()) {
            Class<?> current = queue.poll();
            if (current == null || current == Object.class || !visited.add(current)) {
                continue;
            }
            Class<?> superClass = current.getSuperclass();
            if (superClass != null && superClass != Object.class) {
                queue.add(superClass);
            }
            for (Class<?> iface : current.getInterfaces()) {
                queue.add(iface);
            }
        }
        return visited;
    }

    private Set<Method> collectMethodHierarchy(Set<Class<?>> types, Method specificMethod, Method rawMethod) {
        Set<Method> methods = new LinkedHashSet<>();
        methods.add(specificMethod);
        methods.add(rawMethod);
        String methodName = specificMethod.getName();
        Class<?>[] parameterTypes = specificMethod.getParameterTypes();
        for (Class<?> type : types) {
            try {
                Method declared = type.getDeclaredMethod(methodName, parameterTypes);
                methods.add(declared);
            } catch (NoSuchMethodException ignored) {
                // 该层级未声明此方法，继续遍历其余层级
            }
        }
        return methods;
    }

    private void requireAuthenticated() {
        if (UserContextHolder.get() == null) {
            throw new AuthException();
        }
    }

    private void checkRoles(PermissionChecker permissionChecker,
                            List<RequireRole> roles,
                            List<RequireAnyRole> anyRoles) {
        Set<String> requiredRoles = new LinkedHashSet<>();
        for (RequireRole role : roles) {
            requiredRoles.add(role.value());
        }
        for (String role : requiredRoles) {
            if (!permissionChecker.hasRole(role)) {
                throw new ForbiddenException("缺少角色：" + role);
            }
        }
        for (RequireAnyRole anyRole : anyRoles) {
            List<String> candidates = Arrays.asList(anyRole.value());
            if (!permissionChecker.hasAnyRole(candidates)) {
                throw new ForbiddenException("缺少任一角色：" + String.join(",", anyRole.value()));
            }
        }
    }

    private Set<String> checkPermissions(PermissionChecker permissionChecker,
                                         List<RequirePermission> permissions,
                                         List<RequireAnyPermission> anyPermissions) {
        Set<String> requiredPermissions = new LinkedHashSet<>();
        for (RequirePermission permission : permissions) {
            requiredPermissions.add(permission.value());
        }
        Set<String> granted = new LinkedHashSet<>();
        for (String permission : requiredPermissions) {
            if (!permissionChecker.hasPermission(permission)) {
                throw new ForbiddenException("缺少权限：" + permission);
            }
            if (permission != null && !permission.isBlank()) {
                granted.add(permission.trim());
            }
        }
        for (RequireAnyPermission anyPermission : anyPermissions) {
            List<String> candidates = Arrays.asList(anyPermission.value());
            if (!permissionChecker.hasAnyPermission(candidates)) {
                throw new ForbiddenException("缺少任一权限：" + String.join(",", anyPermission.value()));
            }
            // 记录本次 @RequireAnyPermission 中主体真实已拥有的候选权限，绝不把未授权候选权限放入已授权集合
            for (String candidate : candidates) {
                if (candidate != null && !candidate.isBlank() && permissionChecker.hasPermission(candidate.trim())) {
                    granted.add(candidate.trim());
                }
            }
        }
        return granted.isEmpty() ? Set.of() : Set.copyOf(granted);
    }

    private AuthorizedOperationContext resolveOperationContext(List<RequirePermission> permissions,
                                                               List<RequireAnyPermission> anyPermissions,
                                                               Set<String> grantedPermissions) {
        if (permissions.isEmpty() && anyPermissions.isEmpty()) {
            return null;
        }
        if (!anyPermissions.isEmpty()) {
            return AuthorizedOperationContext.ofAmbiguous(grantedPermissions);
        }
        Set<String> distinctCodes = new LinkedHashSet<>();
        for (RequirePermission permission : permissions) {
            String value = permission.value();
            if (value == null || value.isBlank()) {
                return AuthorizedOperationContext.ofAmbiguous(grantedPermissions);
            }
            distinctCodes.add(value.trim());
        }
        if (distinctCodes.size() == 1) {
            return AuthorizedOperationContext.unique(distinctCodes.iterator().next());
        }
        return AuthorizedOperationContext.ofAmbiguous(grantedPermissions);
    }

    private <A extends Annotation> boolean hasAny(List<AnnotatedElement> elements, Class<A> annotationType) {
        for (AnnotatedElement element : elements) {
            if (AnnotatedElementUtils.getMergedAnnotation(element, annotationType) != null) {
                return true;
            }
        }
        return false;
    }

    private <A extends Annotation> List<A> findAll(List<AnnotatedElement> elements, Class<A> annotationType) {
        List<A> found = new ArrayList<>();
        for (AnnotatedElement element : elements) {
            A annotation = AnnotatedElementUtils.getMergedAnnotation(element, annotationType);
            if (annotation != null && !found.contains(annotation)) {
                found.add(annotation);
            }
        }
        return found;
    }
}
