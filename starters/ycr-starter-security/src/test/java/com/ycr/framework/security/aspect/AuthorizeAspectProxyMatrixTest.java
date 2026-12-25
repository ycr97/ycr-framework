package com.ycr.framework.security.aspect;

import com.ycr.framework.context.autoconfigure.ContextAutoConfiguration;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.security.annotation.RequireAnyPermission;
import com.ycr.framework.security.annotation.RequireAnyRole;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.annotation.RequireRole;
import com.ycr.framework.security.autoconfigure.SecurityAutoConfiguration;
import com.ycr.framework.security.exception.AuthException;
import com.ycr.framework.security.exception.ForbiddenException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.util.AopTestUtils;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P2-R3 真实代理矩阵测试：分别在 JDK 动态代理（proxy-target-class=false）与 CGLIB 类代理
 * （proxy-target-class=true）下验证接口级、实现级、双层同类型注解叠加、Any 独立判定、
 * 跨层类+方法组合、匿名拒绝、业务零执行以及无关 Bean 不被无差别代理。
 */
class AuthorizeAspectProxyMatrixTest {

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
    }

    private ApplicationContextRunner runnerForProxyMode(boolean proxyTargetClass) {
        return new ApplicationContextRunner()
                .withPropertyValues("spring.aop.proxy-target-class=" + proxyTargetClass)
                .withConfiguration(AutoConfigurations.of(
                        AopAutoConfiguration.class,
                        ContextAutoConfiguration.class,
                        SecurityAutoConfiguration.class))
                .withUserConfiguration(MatrixConfig.class);
    }

    private void assertExpectedProxyType(Object bean, boolean proxyTargetClass) {
        assertThat(AopUtils.isAopProxy(bean)).isTrue();
        if (proxyTargetClass) {
            assertThat(AopUtils.isCglibProxy(bean)).isTrue();
        } else {
            assertThat(AopUtils.isJdkDynamicProxy(bean)).isTrue();
        }
    }

    private void setUser(Set<String> roles, Set<String> permissions) {
        UserContext userContext = new UserContext();
        userContext.setUserId(100L);
        userContext.setUsername("matrix-tester");
        userContext.setRoles(roles);
        userContext.setPermissions(permissions);
        UserContextHolder.set(userContext);
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 仅接口方法声明 RequirePermission")
    @ValueSource(booleans = {false, true})
    @DisplayName("仅接口方法声明 RequirePermission 在 JDK/CGLIB 下均必须拦截")
    void interfaceOnlyMethodPermissionShouldBeEnforced(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            InterfaceOnlyMethodPermApi api = context.getBean(InterfaceOnlyMethodPermApi.class);
            InterfaceOnlyMethodPermApiImpl target = AopTestUtils.getTargetObject(api);
            assertExpectedProxyType(api, proxyTargetClass);

            assertThatThrownBy(api::execute).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();

            setUser(Set.of(), Set.of("other:perm"));
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();

            setUser(Set.of(), Set.of("iface:read"));
            assertThat(api.execute()).isEqualTo("iface-method-ok");
            assertThat(target.executions.get()).isEqualTo(1);
            assertThat(target.lastOperation).isNotNull();
            assertThat(target.lastOperation.ambiguous()).isFalse();
            assertThat(target.lastOperation.permissionCode()).isEqualTo("iface:read");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 仅接口类声明 RequireRole")
    @ValueSource(booleans = {false, true})
    @DisplayName("仅接口类声明 RequireRole 在 JDK/CGLIB 下均必须拦截")
    void interfaceOnlyClassRoleShouldBeEnforced(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            InterfaceOnlyClassRoleApi api = context.getBean(InterfaceOnlyClassRoleApi.class);
            InterfaceOnlyClassRoleApiImpl target = AopTestUtils.getTargetObject(api);
            assertExpectedProxyType(api, proxyTargetClass);

            assertThatThrownBy(api::execute).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("USER"), Set.of());
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("IFACE_ADMIN"), Set.of());
            assertThat(api.execute()).isEqualTo("iface-class-ok");
            assertThat(target.executions.get()).isEqualTo(1);
        });
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 仅实现类方法声明 RequirePermission")
    @ValueSource(booleans = {false, true})
    @DisplayName("仅实现类方法声明 RequirePermission 在 JDK/CGLIB 下均必须拦截")
    void implOnlyMethodPermissionShouldBeEnforced(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            ImplOnlyMethodPermApi api = context.getBean(ImplOnlyMethodPermApi.class);
            ImplOnlyMethodPermApiImpl target = AopTestUtils.getTargetObject(api);
            assertExpectedProxyType(api, proxyTargetClass);

            assertThatThrownBy(api::execute).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("other:perm"));
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("impl:write"));
            assertThat(api.execute()).isEqualTo("impl-method-ok");
            assertThat(target.executions.get()).isEqualTo(1);
            assertThat(target.lastOperation).isNotNull();
            assertThat(target.lastOperation.permissionCode()).isEqualTo("impl:write");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 仅实现类声明 RequireRole")
    @ValueSource(booleans = {false, true})
    @DisplayName("仅实现类声明 RequireRole 在 JDK/CGLIB 下均必须拦截")
    void implOnlyClassRoleShouldBeEnforced(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            ImplOnlyClassRoleApi api = context.getBean(ImplOnlyClassRoleApi.class);
            ImplOnlyClassRoleApiImpl target = AopTestUtils.getTargetObject(api);
            assertExpectedProxyType(api, proxyTargetClass);

            assertThatThrownBy(api::execute).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("USER"), Set.of());
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("IMPL_ADMIN"), Set.of());
            assertThat(api.execute()).isEqualTo("impl-class-ok");
            assertThat(target.executions.get()).isEqualTo(1);
        });
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 接口方法与实现方法声明不同权限码")
    @ValueSource(booleans = {false, true})
    @DisplayName("接口方法与实现方法声明不同 RequirePermission 时必须全部叠加且操作依据为歧义")
    void interfaceAndImplDifferentPermissionsShouldBothBeRequired(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            CustomerApi api = context.getBean(CustomerApi.class);
            CustomerApiImpl target = AopTestUtils.getTargetObject(api);
            assertExpectedProxyType(api, proxyTargetClass);

            assertThatThrownBy(api::execute).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("customer:read"));
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("customer:export"));
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("customer:read", "customer:export"));
            assertThat(api.execute()).isEqualTo("ok");
            assertThat(target.executions.get()).isEqualTo(1);
            assertThat(target.lastOperation).isNotNull();
            assertThat(target.lastOperation.ambiguous()).isTrue();
            assertThat(target.lastOperation.permissionCode()).isNull();
            assertThat(target.observedStackDepth).isEqualTo(1);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 接口类与实现类声明不同角色")
    @ValueSource(booleans = {false, true})
    @DisplayName("接口类与实现类声明不同 RequireRole 时必须全部叠加")
    void interfaceAndImplDifferentRolesShouldBothBeRequired(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            DualClassRoleApi api = context.getBean(DualClassRoleApi.class);
            DualClassRoleApiImpl target = AopTestUtils.getTargetObject(api);
            assertExpectedProxyType(api, proxyTargetClass);

            assertThatThrownBy(api::execute).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("IFACE_ROLE"), Set.of());
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("IMPL_ROLE"), Set.of());
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("IFACE_ROLE", "IMPL_ROLE"), Set.of());
            assertThat(api.execute()).isEqualTo("dual-role-ok");
            assertThat(target.executions.get()).isEqualTo(1);
        });
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 接口与实现分别声明 RequireAnyRole")
    @ValueSource(booleans = {false, true})
    @DisplayName("接口与实现分别声明 RequireAnyRole 时每层内部OR且跨层AND")
    void interfaceAndImplAnyRolesShouldBeEvaluatedIndependently(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            DualAnyRoleApi api = context.getBean(DualAnyRoleApi.class);
            DualAnyRoleApiImpl target = AopTestUtils.getTargetObject(api);
            assertExpectedProxyType(api, proxyTargetClass);

            assertThatThrownBy(api::execute).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("R1"), Set.of());
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("R3"), Set.of());
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("R2", "R4"), Set.of());
            assertThat(api.execute()).isEqualTo("dual-any-role-ok");
            assertThat(target.executions.get()).isEqualTo(1);
        });
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 接口与实现分别声明 RequireAnyPermission")
    @ValueSource(booleans = {false, true})
    @DisplayName("接口与实现分别声明 RequireAnyPermission 时每层内部OR、跨层AND且操作依据为歧义")
    void interfaceAndImplAnyPermissionsShouldBeEvaluatedIndependently(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            DualAnyPermApi api = context.getBean(DualAnyPermApi.class);
            DualAnyPermApiImpl target = AopTestUtils.getTargetObject(api);
            assertExpectedProxyType(api, proxyTargetClass);

            assertThatThrownBy(api::execute).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("p1"));
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("p3"));
            assertThatThrownBy(api::execute).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("p1", "p4"));
            assertThat(api.execute()).isEqualTo("dual-any-perm-ok");
            assertThat(target.executions.get()).isEqualTo(1);
            assertThat(target.lastOperation).isNotNull();
            assertThat(target.lastOperation.ambiguous()).isTrue();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    @ParameterizedTest(name = "proxyTargetClass={0}: 类级约束与方法级约束跨接口与实现交叉及异常清理")
    @ValueSource(booleans = {false, true})
    @DisplayName("接口类角色与实现方法权限交叉叠加，异常退出后清理操作上下文且无关Bean不被代理")
    void crossLayerClassAndMethodConstraintsAndUnrelatedBeanBoundary(boolean proxyTargetClass) {
        runnerForProxyMode(proxyTargetClass).run(context -> {
            CrossLayerApi api = context.getBean(CrossLayerApi.class);
            CrossLayerApiImpl target = AopTestUtils.getTargetObject(api);
            UnrelatedPlainService plain = context.getBean(UnrelatedPlainService.class);

            assertExpectedProxyType(api, proxyTargetClass);
            assertThat(AopUtils.isAopProxy(plain)).isFalse();
            assertThat(plain.ping()).isEqualTo("pong");

            assertThatThrownBy(api::operate).isInstanceOf(AuthException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("CROSS_ROLE"), Set.of());
            assertThatThrownBy(api::operate).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of(), Set.of("cross:op"));
            assertThatThrownBy(api::operate).isInstanceOf(ForbiddenException.class);
            assertThat(target.executions.get()).isZero();

            setUser(Set.of("CROSS_ROLE"), Set.of("cross:op"));
            assertThat(api.operate()).isEqualTo("cross-ok");
            assertThat(target.executions.get()).isEqualTo(1);
            assertThat(target.lastOperation).isNotNull();
            assertThat(target.lastOperation.permissionCode()).isEqualTo("cross:op");
            assertThat(target.observedStackDepth).isEqualTo(1);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();

            setUser(Set.of("CROSS_ROLE"), Set.of("cross:fail"));
            assertThatThrownBy(api::failAfterAuth).isInstanceOf(IllegalStateException.class);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
        });
    }

    @Configuration
    static class MatrixConfig {

        @Bean
        InterfaceOnlyMethodPermApi interfaceOnlyMethodPermApi() {
            return new InterfaceOnlyMethodPermApiImpl();
        }

        @Bean
        InterfaceOnlyClassRoleApi interfaceOnlyClassRoleApi() {
            return new InterfaceOnlyClassRoleApiImpl();
        }

        @Bean
        ImplOnlyMethodPermApi implOnlyMethodPermApi() {
            return new ImplOnlyMethodPermApiImpl();
        }

        @Bean
        ImplOnlyClassRoleApi implOnlyClassRoleApi() {
            return new ImplOnlyClassRoleApiImpl();
        }

        @Bean
        CustomerApi customerApi() {
            return new CustomerApiImpl();
        }

        @Bean
        DualClassRoleApi dualClassRoleApi() {
            return new DualClassRoleApiImpl();
        }

        @Bean
        DualAnyRoleApi dualAnyRoleApi() {
            return new DualAnyRoleApiImpl();
        }

        @Bean
        DualAnyPermApi dualAnyPermApi() {
            return new DualAnyPermApiImpl();
        }

        @Bean
        CrossLayerApi crossLayerApi() {
            return new CrossLayerApiImpl();
        }

        @Bean
        UnrelatedPlainService unrelatedPlainService() {
            return new UnrelatedPlainService();
        }
    }

    interface InterfaceOnlyMethodPermApi {

        @RequirePermission("iface:read")
        String execute();
    }

    static class InterfaceOnlyMethodPermApiImpl implements InterfaceOnlyMethodPermApi {

        final AtomicInteger executions = new AtomicInteger();
        AuthorizedOperationContext lastOperation;

        @Override
        public String execute() {
            executions.incrementAndGet();
            lastOperation = AuthorizedOperationContextHolder.current();
            return "iface-method-ok";
        }
    }

    @RequireRole("IFACE_ADMIN")
    interface InterfaceOnlyClassRoleApi {

        String execute();
    }

    static class InterfaceOnlyClassRoleApiImpl implements InterfaceOnlyClassRoleApi {

        final AtomicInteger executions = new AtomicInteger();

        @Override
        public String execute() {
            executions.incrementAndGet();
            return "iface-class-ok";
        }
    }

    interface ImplOnlyMethodPermApi {

        String execute();
    }

    static class ImplOnlyMethodPermApiImpl implements ImplOnlyMethodPermApi {

        final AtomicInteger executions = new AtomicInteger();
        AuthorizedOperationContext lastOperation;

        @Override
        @RequirePermission("impl:write")
        public String execute() {
            executions.incrementAndGet();
            lastOperation = AuthorizedOperationContextHolder.current();
            return "impl-method-ok";
        }
    }

    interface ImplOnlyClassRoleApi {

        String execute();
    }

    @RequireRole("IMPL_ADMIN")
    static class ImplOnlyClassRoleApiImpl implements ImplOnlyClassRoleApi {

        final AtomicInteger executions = new AtomicInteger();

        @Override
        public String execute() {
            executions.incrementAndGet();
            return "impl-class-ok";
        }
    }

    interface CustomerApi {

        @RequirePermission("customer:read")
        String execute();
    }

    static class CustomerApiImpl implements CustomerApi {

        final AtomicInteger executions = new AtomicInteger();
        AuthorizedOperationContext lastOperation;
        int observedStackDepth;

        @Override
        @RequirePermission("customer:export")
        public String execute() {
            executions.incrementAndGet();
            lastOperation = AuthorizedOperationContextHolder.current();
            observedStackDepth = AuthorizedOperationContextHolder.stack().size();
            return "ok";
        }
    }

    @RequireRole("IFACE_ROLE")
    interface DualClassRoleApi {

        String execute();
    }

    @RequireRole("IMPL_ROLE")
    static class DualClassRoleApiImpl implements DualClassRoleApi {

        final AtomicInteger executions = new AtomicInteger();

        @Override
        public String execute() {
            executions.incrementAndGet();
            return "dual-role-ok";
        }
    }

    @RequireAnyRole({"R1", "R2"})
    interface DualAnyRoleApi {

        String execute();
    }

    @RequireAnyRole({"R3", "R4"})
    static class DualAnyRoleApiImpl implements DualAnyRoleApi {

        final AtomicInteger executions = new AtomicInteger();

        @Override
        public String execute() {
            executions.incrementAndGet();
            return "dual-any-role-ok";
        }
    }

    interface DualAnyPermApi {

        @RequireAnyPermission({"p1", "p2"})
        String execute();
    }

    static class DualAnyPermApiImpl implements DualAnyPermApi {

        final AtomicInteger executions = new AtomicInteger();
        AuthorizedOperationContext lastOperation;

        @Override
        @RequireAnyPermission({"p3", "p4"})
        public String execute() {
            executions.incrementAndGet();
            lastOperation = AuthorizedOperationContextHolder.current();
            return "dual-any-perm-ok";
        }
    }

    @RequireRole("CROSS_ROLE")
    interface CrossLayerApi {

        String operate();

        void failAfterAuth();
    }

    static class CrossLayerApiImpl implements CrossLayerApi {

        final AtomicInteger executions = new AtomicInteger();
        AuthorizedOperationContext lastOperation;
        int observedStackDepth;

        @Override
        @RequirePermission("cross:op")
        public String operate() {
            executions.incrementAndGet();
            lastOperation = AuthorizedOperationContextHolder.current();
            observedStackDepth = AuthorizedOperationContextHolder.stack().size();
            return "cross-ok";
        }

        @Override
        @RequirePermission("cross:fail")
        public void failAfterAuth() {
            throw new IllegalStateException("fail-after-auth");
        }
    }

    static class UnrelatedPlainService {

        public String ping() {
            return "pong";
        }
    }
}
