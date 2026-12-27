package com.ycr.framework.data.permission;

import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.data.mp.autoconfigure.MybatisPlusAutoConfiguration;
import com.ycr.framework.data.permission.annotation.DataPermissionIgnore;
import com.ycr.framework.data.permission.aspect.DataPermissionAspect;
import com.ycr.framework.data.permission.handler.DataPermissionHandler;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import com.ycr.framework.data.permission.scope.DataScopeResolver;
import com.ycr.framework.tenant.autoconfigure.TenantAutoConfiguration;
import com.ycr.framework.tenant.autoconfigure.TenantProperties;
import com.ycr.framework.tenant.handler.YcrTenantLineHandler;
import net.sf.jsqlparser.expression.Expression;
import org.apache.ibatis.mapping.SqlCommandType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P3.3 核心缺陷回归测试：用于先证实现有实现存在违背 V1.1.1 §6 契约的缺陷，修复后全部转为 PASS。
 */
class DataPermissionContractRegressionTest {

    @AfterEach
    void tearDown() {
        DataScopeContext.clear();
        AuthorizedOperationContextHolder.clear();
        InterceptorIgnoreHelper.clearIgnoreStrategy();
    }

    @Test
    @DisplayName("缺陷1：受治理表仅有SELECT规则时UPDATE必须fail-closed拒绝而非返回null放行")
    void governedTableWithSelectOnlyRuleMustDenyUpdate() {
        DataPermissionHandler handler = new DataPermissionHandler(List.of("orders"));
        handler.addRule(new DataPermissionRule() {
            @Override
            public String table() {
                return "orders";
            }

            @Override
            public Predicate predicate(DataScope scope) {
                return Predicate.eq("owner_id", 1001L);
            }

            @Override
            public Set<SqlCommandType> commands() {
                return EnumSet.of(SqlCommandType.SELECT);
            }
        });

        Expression expr = handler.buildExpression("orders", DataScope.empty(), SqlCommandType.UPDATE, "m.update");
        assertThat(expr).isNotNull();
        assertThat(expr.toString()).isEqualTo("1 = 0");
    }

    @Test
    @DisplayName("缺陷2：同一请求先读后写切换操作后不得复用上一操作缓存的DataScope")
    void switchingOperationInSameRequestMustNotReuseStaleDataScope() {
        DataScopeResolver resolver = () -> {
            AuthorizedOperationContext op = AuthorizedOperationContextHolder.current();
            if (op != null && "customer:read".equals(op.permissionCode())) {
                return DataScope.builder().dimension("dept", List.of(10L)).build();
            }
            if (op != null && "customer:update".equals(op.permissionCode())) {
                return DataScope.builder().dimension("owner", List.of(1001L)).build();
            }
            return DataScope.empty();
        };

        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        DataScope readScope = DataScopeContext.get(resolver);
        AuthorizedOperationContextHolder.pop();

        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:update"));
        DataScope updateScope = DataScopeContext.get(resolver);
        AuthorizedOperationContextHolder.pop();

        assertThat(readScope.has("dept")).isTrue();
        assertThat(updateScope.has("owner")).isTrue();
        assertThat(updateScope.has("dept")).isFalse();
    }

    @Test
    @DisplayName("缺陷3：嵌套@DataPermissionIgnore退出后必须恢复外层策略并保留其他MP忽略标志")
    void nestedIgnoreExitMustRestorePreviousIgnoreStrategyAndPreserveOtherFlags() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class))
                .withBean(DataPermissionAspect.class)
                .withBean(NestedIgnoreService.class)
                .run(context -> {
                    NestedIgnoreService service = context.getBean(NestedIgnoreService.class);
                    InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().blockAttack(true).build());

                    service.outerIgnore(service);

                    assertThat(InterceptorIgnoreHelper.willIgnoreBlockAttack("any.ms")).isTrue();
                    assertThat(InterceptorIgnoreHelper.willIgnoreDataPermission("any.ms")).isFalse();
                });
    }

    @Test
    @DisplayName("缺陷4：用户自定义MybatisPlusInterceptor链序违反Tenant->DataPermission->Pagination时必须启动失败")
    void wrongOrderCustomMybatisPlusInterceptorMustFailAtStartup() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        MybatisPlusAutoConfiguration.class,
                        TenantAutoConfiguration.class))
                .withBean("customInterceptor", MybatisPlusInterceptor.class, () -> {
                    MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
                    mp.addInnerInterceptor(new PaginationInnerInterceptor());
                    mp.addInnerInterceptor(new TenantLineInnerInterceptor(new YcrTenantLineHandler(new TenantProperties())));
                    return mp;
                })
                .run(context -> assertThat(context).hasFailed());
    }

    static class NestedIgnoreService {

        @DataPermissionIgnore
        public void outerIgnore(NestedIgnoreService selfProxy) {
            selfProxy.innerIgnore();
            assertThat(InterceptorIgnoreHelper.willIgnoreDataPermission("any.ms")).isTrue();
            assertThat(InterceptorIgnoreHelper.willIgnoreBlockAttack("any.ms")).isTrue();
        }

        @DataPermissionIgnore
        public void innerIgnore() {
            assertThat(InterceptorIgnoreHelper.willIgnoreDataPermission("any.ms")).isTrue();
            assertThat(InterceptorIgnoreHelper.willIgnoreBlockAttack("any.ms")).isTrue();
        }
    }
}
