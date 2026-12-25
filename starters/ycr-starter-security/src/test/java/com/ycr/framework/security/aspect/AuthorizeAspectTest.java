package com.ycr.framework.security.aspect;

import com.ycr.framework.context.autoconfigure.ContextAutoConfiguration;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.security.annotation.RequireAnyPermission;
import com.ycr.framework.security.annotation.RequireAnyRole;
import com.ycr.framework.security.annotation.RequireLogin;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.annotation.RequireRole;
import com.ycr.framework.security.autoconfigure.SecurityAutoConfiguration;
import com.ycr.framework.security.checker.PermissionChecker;
import com.ycr.framework.security.exception.AuthException;
import com.ycr.framework.security.exception.ForbiddenException;
import com.ycr.framework.security.util.SecurityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.util.AopTestUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AuthorizeAspect 真实 Spring 代理测试：覆盖类+方法全叠加矩阵、Any 独立判定、
 * 自定义 PermissionChecker 与 SecurityUtils 一致性、JDK 动态代理与栈式操作依据。
 */
class AuthorizeAspectTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    AopAutoConfiguration.class,
                    ContextAutoConfiguration.class,
                    SecurityAutoConfiguration.class))
            .withUserConfiguration(TestConfig.class);

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
    }

    @Test
    @DisplayName("类级与方法级授权约束必须全部叠加且拒绝时业务方法不执行")
    void classAndMethodConstraintsShouldStackWithoutShortCircuit() {
        runner.run(context -> {
            AdminRoleClassService adminService = context.getBean(AdminRoleClassService.class);
            LoginClassService loginClassService = context.getBean(LoginClassService.class);
            PermAClassService permAService = context.getBean(PermAClassService.class);
            AnyRoleABClassService anyRoleService = context.getBean(AnyRoleABClassService.class);
            AnyPermClassService anyPermService = context.getBean(AnyPermClassService.class);
            UnannotatedClassService methodOnlyService = context.getBean(UnannotatedClassService.class);

            AdminRoleClassService adminTarget = AopTestUtils.getTargetObject(adminService);
            LoginClassService loginClassTarget = AopTestUtils.getTargetObject(loginClassService);
            PermAClassService permATarget = AopTestUtils.getTargetObject(permAService);
            AnyRoleABClassService anyRoleTarget = AopTestUtils.getTargetObject(anyRoleService);
            UnannotatedClassService methodOnlyTarget = AopTestUtils.getTargetObject(methodOnlyService);

            assertThat(AopUtils.isAopProxy(adminService)).isTrue();

            // 1. 匿名用户访问任何受保护入口 -> 拒绝，业务未执行
            assertThatThrownBy(adminService::loginOnly).isInstanceOf(AuthException.class);
            assertThatThrownBy(methodOnlyService::onlyMethodPerm).isInstanceOf(AuthException.class);
            assertThat(adminTarget.executions.get()).isZero();
            assertThat(methodOnlyTarget.executions.get()).isZero();

            // 2. 类 RequireRole(ADMIN) + 方法 RequireLogin，普通登录用户 -> 拒绝
            setUser(Set.of("USER"), Set.of());
            assertThatThrownBy(adminService::loginOnly).isInstanceOf(ForbiddenException.class);
            assertThat(adminTarget.executions.get()).isZero();

            // 3. 类 RequireLogin + 方法 RequireRole(ADMIN)，普通登录用户 -> 拒绝
            assertThatThrownBy(loginClassService::adminAction).isInstanceOf(ForbiddenException.class);
            assertThat(loginClassTarget.executions.get()).isZero();

            // 4. 类 RequireRole(ADMIN) + 方法 RequirePermission(customer:write)，仅有 ADMIN -> 拒绝
            setUser(Set.of("ADMIN"), Set.of());
            assertThatThrownBy(adminService::writeCustomer).isInstanceOf(ForbiddenException.class);
            assertThat(adminTarget.executions.get()).isZero();

            // 5. 类 RequireRole(ADMIN) + 方法 RequirePermission(customer:write)，仅有权限无 ADMIN -> 拒绝
            setUser(Set.of("USER"), Set.of("customer:write"));
            assertThatThrownBy(adminService::writeCustomer).isInstanceOf(ForbiddenException.class);
            assertThat(adminTarget.executions.get()).isZero();

            // 6. 类 RequireRole(ADMIN) + 方法 RequirePermission(customer:write)，两者均满足 -> 通过
            setUser(Set.of("ADMIN"), Set.of("customer:write"));
            assertThat(adminService.writeCustomer()).isEqualTo("written");
            assertThat(adminTarget.executions.get()).isEqualTo(1);

            // 7. 类有注解、方法无注解，不满足类约束 -> 拒绝
            setUser(Set.of("USER"), Set.of());
            assertThatThrownBy(adminService::unannotatedMethod).isInstanceOf(ForbiddenException.class);
            assertThat(adminTarget.executions.get()).isEqualTo(1);

            // 8. 类无注解、方法有注解，不满足方法约束 -> 拒绝
            assertThatThrownBy(methodOnlyService::onlyMethodPerm).isInstanceOf(ForbiddenException.class);
            assertThat(methodOnlyTarget.executions.get()).isZero();

            // 9. 类 RequirePermission(A) + 方法 RequirePermission(B)，仅有 A -> 拒绝；同时有 A、B -> 通过
            setUser(Set.of(), Set.of("A"));
            assertThatThrownBy(permAService::needB).isInstanceOf(ForbiddenException.class);
            assertThat(permATarget.executions.get()).isZero();

            setUser(Set.of(), Set.of("A", "B"));
            assertThat(permAService.needB()).isEqualTo("ab");
            assertThat(permATarget.executions.get()).isEqualTo(1);

            // 10. 类 RequireAnyRole(A,B) + 方法 RequireAnyRole(C,D)，仅有 A -> 拒绝；同时有 A、C -> 通过
            setUser(Set.of("A"), Set.of());
            assertThatThrownBy(anyRoleService::needCorD).isInstanceOf(ForbiddenException.class);
            assertThat(anyRoleTarget.executions.get()).isZero();

            setUser(Set.of("A", "C"), Set.of());
            assertThat(anyRoleService.needCorD()).isEqualTo("ac");
            assertThat(anyRoleTarget.executions.get()).isEqualTo(1);

            // 11. 类 RequireRole(ADMIN) + 方法 RequireAnyPermission(p1,p2) 混合
            setUser(Set.of("ADMIN"), Set.of("other"));
            assertThatThrownBy(adminService::anyPermissionAction).isInstanceOf(ForbiddenException.class);
            setUser(Set.of("USER"), Set.of("p1"));
            assertThatThrownBy(adminService::anyPermissionAction).isInstanceOf(ForbiddenException.class);
            setUser(Set.of("ADMIN"), Set.of("p2"));
            assertThat(adminService.anyPermissionAction()).isEqualTo("any-perm");

            // 12. 类 RequireAnyPermission(p1,p2) + 方法 RequirePermission(p3) 混合
            setUser(Set.of(), Set.of("p1"));
            assertThatThrownBy(anyPermService::requireP3).isInstanceOf(ForbiddenException.class);
            setUser(Set.of(), Set.of("p3"));
            assertThatThrownBy(anyPermService::requireP3).isInstanceOf(ForbiddenException.class);
            setUser(Set.of(), Set.of("p2", "p3"));
            assertThat(anyPermService.requireP3()).isEqualTo("p2-p3");
        });
    }

    @Test
    @DisplayName("自定义PermissionChecker与默认实现在匿名和已登录场景下均应与SecurityUtils判定完全一致")
    void customPermissionCheckerShouldBeConsistentWithSecurityUtils() {
        PermissionChecker alwaysAllowOrSelectiveChecker = new PermissionChecker() {
            @Override
            public boolean hasPermission(String permission) {
                return "special:ok".equals(permission) || "p1".equals(permission);
            }

            @Override
            public boolean hasAnyPermission(Collection<String> permissions) {
                return permissions.contains("special:ok") || permissions.contains("p1");
            }

            @Override
            public boolean hasRole(String role) {
                return "ADMIN".equals(role) || "CUSTOM_ADMIN".equals(role);
            }

            @Override
            public boolean hasAnyRole(Collection<String> roles) {
                return roles.contains("ADMIN") || roles.contains("CUSTOM_ADMIN");
            }
        };

        // 1. 默认 Checker：匿名全拒绝，已登录按上下文一致
        runner.run(context -> {
            UnannotatedClassService service = context.getBean(UnannotatedClassService.class);
            UnannotatedClassService rawService = AopTestUtils.getTargetObject(service);
            AdminRoleClassService adminService = context.getBean(AdminRoleClassService.class);
            AdminRoleClassService rawAdmin = AopTestUtils.getTargetObject(adminService);

            // 匿名 + 默认实现
            assertThat(SecurityUtils.hasPermission("customer:read")).isFalse();
            assertThat(SecurityUtils.hasPermissionOr("customer:read", "other")).isFalse();
            assertThat(SecurityUtils.hasPermissionAnd("customer:read", "other")).isFalse();
            assertThat(SecurityUtils.hasRole("ADMIN")).isFalse();
            assertThat(SecurityUtils.hasRoleOr("ADMIN", "USER")).isFalse();
            assertThat(SecurityUtils.hasRoleAnd("ADMIN", "USER")).isFalse();
            assertThatThrownBy(service::onlyMethodPerm).isInstanceOf(AuthException.class);
            assertThatThrownBy(adminService::unannotatedMethod).isInstanceOf(AuthException.class);
            assertThat(rawService.executions.get()).isZero();
            assertThat(rawAdmin.executions.get()).isZero();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();

            // 已登录 + 默认实现
            setUser(Set.of("ADMIN"), Set.of("customer:read"));
            assertThat(SecurityUtils.hasPermission("customer:read")).isTrue();
            assertThat(SecurityUtils.hasRole("ADMIN")).isTrue();
            assertThat(service.onlyMethodPerm()).isEqualTo("read");
            assertThat(adminService.unannotatedMethod()).isEqualTo("unannotated");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });

        UserContextHolder.clear();

        // 2. 自定义 Checker（即使对目标角色/权限恒返回 true）：匿名仍必须与注解一致全部拒绝
        runner.withBean(PermissionChecker.class, () -> alwaysAllowOrSelectiveChecker)
                .run(context -> {
                    UnannotatedClassService service = context.getBean(UnannotatedClassService.class);
                    UnannotatedClassService rawService = AopTestUtils.getTargetObject(service);
                    AdminRoleClassService adminService = context.getBean(AdminRoleClassService.class);
                    AdminRoleClassService rawAdmin = AopTestUtils.getTargetObject(adminService);

                    // 匿名 + 自定义返回 true -> SecurityUtils 与 @Require* 均必须拒绝，业务 0 次执行且无操作上下文残留
                    assertThat(SecurityUtils.hasPermission("special:ok")).isFalse();
                    assertThat(SecurityUtils.hasPermissionOr("special:ok", "x")).isFalse();
                    assertThat(SecurityUtils.hasPermissionAnd("special:ok", "p1")).isFalse();
                    assertThat(SecurityUtils.hasRole("ADMIN")).isFalse();
                    assertThat(SecurityUtils.hasRoleOr("ADMIN", "CUSTOM_ADMIN")).isFalse();
                    assertThat(SecurityUtils.hasRoleAnd("ADMIN", "CUSTOM_ADMIN")).isFalse();
                    assertThatThrownBy(service::specialPermission).isInstanceOf(AuthException.class);
                    assertThatThrownBy(adminService::anyPermissionAction).isInstanceOf(AuthException.class);
                    assertThat(rawService.executions.get()).isZero();
                    assertThat(rawAdmin.executions.get()).isZero();
                    assertThat(AuthorizedOperationContextHolder.current()).isNull();
                    assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();

                    // 已登录 + 自定义允许/拒绝 -> SecurityUtils 与 @Require* 一致
                    setUser(Set.of(), Set.of());
                    assertThat(SecurityUtils.hasPermission("special:ok")).isTrue();
                    assertThat(SecurityUtils.hasPermission("customer:read")).isFalse();
                    assertThat(SecurityUtils.hasPermissionOr("p1", "p2")).isTrue();
                    assertThat(SecurityUtils.hasPermissionAnd("special:ok", "p1")).isTrue();
                    assertThat(SecurityUtils.hasRole("ADMIN")).isTrue();
                    assertThat(SecurityUtils.hasRole("CUSTOM_ADMIN")).isTrue();
                    assertThat(SecurityUtils.hasRole("OTHER")).isFalse();
                    assertThat(service.specialPermission()).isEqualTo("special");
                    assertThat(adminService.anyPermissionAction()).isEqualTo("any-perm");
                    assertThatThrownBy(service::onlyMethodPerm).isInstanceOf(ForbiddenException.class);
                    assertThat(rawService.executions.get()).isEqualTo(1);
                    assertThat(AuthorizedOperationContextHolder.current()).isNull();
                });
    }

    @Test
    @DisplayName("JDK动态代理接口与实现类注解应正确叠加")
    void jdkDynamicProxyShouldStackInterfaceAndImplementationAnnotations() {
        runner.withPropertyValues("spring.aop.proxy-target-class=false")
                .run(context -> {
                    JdkSecuredApi api = context.getBean(JdkSecuredApi.class);
                    assertThat(AopUtils.isJdkDynamicProxy(api)).isTrue();

                    // 接口方法要求 perm:jdk，实现类要求 ROLE_JDK
                    setUser(Set.of("ROLE_JDK"), Set.of());
                    assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);

                    setUser(Set.of(), Set.of("perm:jdk"));
                    assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);

                    setUser(Set.of("ROLE_JDK"), Set.of("perm:jdk"));
                    assertThat(api.execute()).isEqualTo("jdk-ok");
                });
    }

    @Test
    @DisplayName("授权成功后应建立栈式操作依据、嵌套恢复、异常清理且歧义不任选首个权限码")
    void authorizedOperationContextShouldSupportNestingAmbiguityAndCleanup() {
        runner.run(context -> {
            NestedOperationOuterService outer = context.getBean(NestedOperationOuterService.class);
            NestedOperationInnerService inner = context.getBean(NestedOperationInnerService.class);
            PermAClassService permAService = context.getBean(PermAClassService.class);
            AdminRoleClassService adminService = context.getBean(AdminRoleClassService.class);

            // 1. 授权失败不建立操作依据
            setUser(Set.of(), Set.of());
            assertThatThrownBy(inner::readOnly).isInstanceOf(ForbiddenException.class);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();

            // 2. 唯一权限码 -> 建立 unique；嵌套 -> 保留外层并压入内层，退出恢复外层；无新权限辅助方法 -> 保留外层
            setUser(Set.of("ADMIN"), Set.of("order:export", "order:read", "A", "B", "p1"));
            List<String> trace = outer.exportWithNestedReadAndHelper();
            assertThat(trace).containsExactly(
                    "outer-before=order:export|depth=1",
                    "helper=order:export|depth=1",
                    "inner=order:read|stack=[order:export,order:read]",
                    "outer-after=order:export|depth=1");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();

            NestedOperationOuterService outerTarget = AopTestUtils.getTargetObject(outer);
            PermAClassService permATarget = AopTestUtils.getTargetObject(permAService);
            AdminRoleClassService adminTarget = AopTestUtils.getTargetObject(adminService);

            // 3. 内层异常退出必须恢复外层并在最外层彻底清理
            assertThatThrownBy(outer::exportWithFailingInner).isInstanceOf(IllegalStateException.class);
            assertThat(outerTarget.observedAfterInnerFailure).isEqualTo("order:export");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();

            // 4. 多权限叠加（类 A + 方法 B）或 AnyPermission -> ambiguous=true, permissionCode=null
            permAService.needB();
            assertThat(permATarget.lastObservedOperation).isNotNull();
            assertThat(permATarget.lastObservedOperation.ambiguous()).isTrue();
            assertThat(permATarget.lastObservedOperation.permissionCode()).isNull();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();

            adminService.anyPermissionAction();
            assertThat(adminTarget.lastObservedOperation).isNotNull();
            assertThat(adminTarget.lastObservedOperation.ambiguous()).isTrue();
            assertThat(adminTarget.lastObservedOperation.permissionCode()).isNull();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    private void setUser(Set<String> roles, Set<String> permissions) {
        UserContext userContext = new UserContext();
        userContext.setUserId(1L);
        userContext.setUsername("tester");
        userContext.setRoles(roles);
        userContext.setPermissions(permissions);
        UserContextHolder.set(userContext);
    }

    @Configuration
    static class TestConfig {

        @Bean
        AdminRoleClassService adminRoleClassService() {
            return new AdminRoleClassService();
        }

        @Bean
        LoginClassService loginClassService() {
            return new LoginClassService();
        }

        @Bean
        PermAClassService permAClassService() {
            return new PermAClassService();
        }

        @Bean
        AnyRoleABClassService anyRoleABClassService() {
            return new AnyRoleABClassService();
        }

        @Bean
        AnyPermClassService anyPermClassService() {
            return new AnyPermClassService();
        }

        @Bean
        UnannotatedClassService unannotatedClassService() {
            return new UnannotatedClassService();
        }

        @Bean
        JdkSecuredApi jdkSecuredApi() {
            return new JdkSecuredApiImpl();
        }

        @Bean
        NestedOperationInnerService nestedOperationInnerService() {
            return new NestedOperationInnerService();
        }

        @Bean
        NestedOperationOuterService nestedOperationOuterService(NestedOperationInnerService inner) {
            return new NestedOperationOuterService(inner);
        }
    }

    @RequireRole("ADMIN")
    static class AdminRoleClassService {

        final AtomicInteger executions = new AtomicInteger();
        AuthorizedOperationContext lastObservedOperation;

        @RequireLogin
        public String loginOnly() {
            executions.incrementAndGet();
            return "login-only";
        }

        @RequirePermission("customer:write")
        public String writeCustomer() {
            executions.incrementAndGet();
            lastObservedOperation = AuthorizedOperationContextHolder.current();
            return "written";
        }

        @RequireAnyPermission({"p1", "p2"})
        public String anyPermissionAction() {
            executions.incrementAndGet();
            lastObservedOperation = AuthorizedOperationContextHolder.current();
            return "any-perm";
        }

        public String unannotatedMethod() {
            executions.incrementAndGet();
            return "unannotated";
        }
    }

    @RequireLogin
    static class LoginClassService {

        final AtomicInteger executions = new AtomicInteger();

        @RequireRole("ADMIN")
        public String adminAction() {
            executions.incrementAndGet();
            return "admin-action";
        }
    }

    @RequirePermission("A")
    static class PermAClassService {

        final AtomicInteger executions = new AtomicInteger();
        AuthorizedOperationContext lastObservedOperation;

        @RequirePermission("B")
        public String needB() {
            executions.incrementAndGet();
            lastObservedOperation = AuthorizedOperationContextHolder.current();
            return "ab";
        }
    }

    @RequireAnyRole({"A", "B"})
    static class AnyRoleABClassService {

        final AtomicInteger executions = new AtomicInteger();

        @RequireAnyRole({"C", "D"})
        public String needCorD() {
            executions.incrementAndGet();
            return "ac";
        }
    }

    @RequireAnyPermission({"p1", "p2"})
    static class AnyPermClassService {

        @RequirePermission("p3")
        public String requireP3() {
            return "p2-p3";
        }
    }

    static class UnannotatedClassService {

        final AtomicInteger executions = new AtomicInteger();

        @RequirePermission("customer:read")
        public String onlyMethodPerm() {
            executions.incrementAndGet();
            return "read";
        }

        @RequirePermission("special:ok")
        public String specialPermission() {
            executions.incrementAndGet();
            return "special";
        }
    }

    interface JdkSecuredApi {

        @RequirePermission("perm:jdk")
        String execute();
    }

    @RequireRole("ROLE_JDK")
    static class JdkSecuredApiImpl implements JdkSecuredApi {

        @Override
        public String execute() {
            return "jdk-ok";
        }
    }

    static class NestedOperationInnerService {

        @RequirePermission("order:read")
        public String readOnly() {
            List<String> codes = AuthorizedOperationContextHolder.stack().stream()
                    .map(AuthorizedOperationContext::permissionCode)
                    .toList();
            return "inner=" + AuthorizedOperationContextHolder.current().permissionCode()
                    + "|stack=[" + String.join(",", codes) + "]";
        }

        @RequireLogin
        public String helperWithLoginOnly() {
            return "helper=" + AuthorizedOperationContextHolder.current().permissionCode()
                    + "|depth=" + AuthorizedOperationContextHolder.stack().size();
        }

        @RequirePermission("order:read")
        public void failingRead() {
            throw new IllegalStateException("boom");
        }
    }

    static class NestedOperationOuterService {

        private final NestedOperationInnerService inner;
        String observedAfterInnerFailure;

        NestedOperationOuterService(NestedOperationInnerService inner) {
            this.inner = inner;
        }

        @RequirePermission("order:export")
        public List<String> exportWithNestedReadAndHelper() {
            List<String> events = new ArrayList<>();
            events.add("outer-before=" + AuthorizedOperationContextHolder.current().permissionCode()
                    + "|depth=" + AuthorizedOperationContextHolder.stack().size());
            events.add(inner.helperWithLoginOnly());
            events.add(inner.readOnly());
            events.add("outer-after=" + AuthorizedOperationContextHolder.current().permissionCode()
                    + "|depth=" + AuthorizedOperationContextHolder.stack().size());
            return events;
        }

        @RequirePermission("order:export")
        public void exportWithFailingInner() {
            try {
                inner.failingRead();
            } catch (IllegalStateException ex) {
                AuthorizedOperationContext restored = AuthorizedOperationContextHolder.current();
                observedAfterInnerFailure = restored == null ? null : restored.permissionCode();
                throw ex;
            }
        }
    }
}
