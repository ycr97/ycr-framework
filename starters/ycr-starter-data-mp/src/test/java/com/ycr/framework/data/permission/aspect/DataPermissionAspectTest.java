package com.ycr.framework.data.permission.aspect;

import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.data.permission.annotation.DataPermission;
import com.ycr.framework.data.permission.annotation.DataPermissionIgnore;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据权限注解切面测试：覆盖类级/方法级、嵌套恢复、异常恢复、外层限制保护与多插件共存。
 */
class DataPermissionAspectTest {

    private static final String ANY_MS_ID = "com.demo.AnyMapper.select";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class))
            .withBean(DataPermissionAspect.class)
            .withBean(DemoService.class)
            .withBean(IgnoredClassService.class);

    @AfterEach
    void tearDown() {
        InterceptorIgnoreHelper.clearIgnoreStrategy();
        AuthorizedOperationContextHolder.clear();
        DataScopeContext.clear();
    }

    @Test
    @DisplayName("方法级Ignore注解应忽略数据权限且退出后恢复无残留")
    void methodIgnoreShouldBypassDataPermissionAndCleanUp() {
        runner.run(context -> {
            DemoService service = context.getBean(DemoService.class);
            assertTrue(service.ignoredMethod());
            assertFalse(InterceptorIgnoreHelper.hasIgnoreStrategy());
            assertFalse(InterceptorIgnoreHelper.willIgnoreTenantLine(ANY_MS_ID));
        });
    }

    @Test
    @DisplayName("普通方法不应忽略数据权限")
    void plainMethodShouldKeepDataPermissionEnabled() {
        runner.run(context -> {
            DemoService service = context.getBean(DemoService.class);
            assertFalse(service.plainMethod());
        });
    }

    @Test
    @DisplayName("类级Ignore下方法级DataPermission应重新启用过滤并在退出后恢复外层状态")
    void classIgnoreWithMethodDataPermissionShouldReEnableAndRestore() {
        runner.run(context -> {
            IgnoredClassService service = context.getBean(IgnoredClassService.class);
            assertTrue(service.normalQuery());
            assertFalse(service.reEnabledQuery());

            // 外层类级 Ignore 调用内层 @DataPermission 重新启用，退出内层后外层仍保持 Ignore
            service.outerCallsReEnabled(service);
            assertFalse(InterceptorIgnoreHelper.hasIgnoreStrategy());
        });
    }

    @Test
    @DisplayName("内外层双Ignore与异常退出均必须恢复进入前策略并保留其他MP忽略标志和租户治理")
    void nestedDoubleIgnoreAndExceptionsShouldRestoreStrategyAndPreserveOtherPlugins() {
        runner.run(context -> {
            DemoService service = context.getBean(DemoService.class);

            // 预先设置其他 MP 插件忽略策略（租户未忽略）
            InterceptorIgnoreHelper.handle(IgnoreStrategy.builder()
                    .blockAttack(true)
                    .illegalSql(true)
                    .others(Map.of("customFlag", true))
                    .build());

            service.outerIgnoreCallsInnerIgnore(service);

            assertTrue(InterceptorIgnoreHelper.willIgnoreBlockAttack(ANY_MS_ID));
            assertTrue(InterceptorIgnoreHelper.willIgnoreIllegalSql(ANY_MS_ID));
            assertTrue(InterceptorIgnoreHelper.willIgnoreOthersByKey(ANY_MS_ID, "customFlag"));
            assertFalse(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
            assertFalse(InterceptorIgnoreHelper.willIgnoreTenantLine(ANY_MS_ID));

            // 异常路径同样恢复
            assertThrows(IllegalStateException.class, () -> service.outerIgnoreCallsFailingInner(service));
            assertTrue(InterceptorIgnoreHelper.willIgnoreBlockAttack(ANY_MS_ID));
            assertFalse(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
            assertFalse(InterceptorIgnoreHelper.willIgnoreTenantLine(ANY_MS_ID));
        });
    }

    @Test
    @DisplayName("外层存在有效范围或活动授权操作时内层@DataPermissionIgnore绝不得解除外层限制")
    void innerIgnoreMustNotLiftOuterActiveDataPermissionRestriction() {
        runner.run(context -> {
            DemoService service = context.getBean(DemoService.class);

            // 1. 外层 @DataPermission 调用内层 @DataPermissionIgnore -> 不得忽略
            assertFalse(service.enforcedOuterCallsInnerIgnore(service));

            // 2. 外层活动授权操作帧（如 @RequirePermission("customer:export")）调用内层 @DataPermissionIgnore -> 不得忽略
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:export"));
            try {
                assertFalse(service.ignoredMethod());
                assertFalse(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
            } finally {
                AuthorizedOperationContextHolder.pop();
            }

            // 3. 外层显式 DataScopeContext.push 调用内层 @DataPermissionIgnore -> 不得忽略
            DataScopeContext.push(DataScope.builder().dimension("self", List.of(1001L)).build());
            try {
                assertFalse(service.ignoredMethod());
                assertFalse(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
            } finally {
                DataScopeContext.pop();
            }

            // 4. 同线程后续无外层限制的独立 Ignore 调用恢复正常
            assertTrue(service.ignoredMethod());
            assertFalse(InterceptorIgnoreHelper.hasIgnoreStrategy());
        });
    }

    static class DemoService {

        @DataPermissionIgnore
        public boolean ignoredMethod() {
            return InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID);
        }

        public boolean plainMethod() {
            return InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID);
        }

        @DataPermission
        public boolean enforcedOuterCallsInnerIgnore(DemoService selfProxy) {
            return selfProxy.ignoredMethod();
        }

        @DataPermissionIgnore
        public void outerIgnoreCallsInnerIgnore(DemoService selfProxy) {
            assertTrue(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
            assertTrue(InterceptorIgnoreHelper.willIgnoreBlockAttack(ANY_MS_ID));
            assertFalse(InterceptorIgnoreHelper.willIgnoreTenantLine(ANY_MS_ID));
            assertTrue(selfProxy.ignoredMethod());
            // 内层退出后外层 Ignore 与其他插件标志仍完整保留
            assertTrue(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
            assertTrue(InterceptorIgnoreHelper.willIgnoreBlockAttack(ANY_MS_ID));
            assertFalse(InterceptorIgnoreHelper.willIgnoreTenantLine(ANY_MS_ID));
        }

        @DataPermissionIgnore
        public void outerIgnoreCallsFailingInner(DemoService selfProxy) {
            try {
                selfProxy.failingIgnoredMethod();
            } finally {
                assertTrue(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
                assertTrue(InterceptorIgnoreHelper.willIgnoreBlockAttack(ANY_MS_ID));
            }
        }

        @DataPermissionIgnore
        public void failingIgnoredMethod() {
            throw new IllegalStateException("inner-boom");
        }
    }

    @DataPermissionIgnore
    static class IgnoredClassService {

        public boolean normalQuery() {
            return InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID);
        }

        @DataPermission
        public boolean reEnabledQuery() {
            return InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID);
        }

        public void outerCallsReEnabled(IgnoredClassService selfProxy) {
            assertTrue(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
            assertFalse(selfProxy.reEnabledQuery());
            // 内层 @DataPermission 退出后恢复外层 Ignore 状态
            assertTrue(InterceptorIgnoreHelper.willIgnoreDataPermission(ANY_MS_ID));
        }
    }
}
