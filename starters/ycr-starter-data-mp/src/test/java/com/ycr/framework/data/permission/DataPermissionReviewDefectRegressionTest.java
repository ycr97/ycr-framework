package com.ycr.framework.data.permission;

import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.data.permission.exception.DataPermissionException;
import com.ycr.framework.data.permission.handler.DataPermissionHandler;
import com.ycr.framework.data.permission.handler.DataPermissionSqlHandler;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import com.ycr.framework.data.permission.scope.DataScopeResolver;
import net.sf.jsqlparser.schema.Table;
import org.apache.ibatis.mapping.SqlCommandType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P3 独立复审缺陷（B1 / B2 / B3）修复前复现与修复后回归测试。
 */
class DataPermissionReviewDefectRegressionTest {

    @AfterEach
    void tearDown() {
        DataScopeContext.clear();
        AuthorizedOperationContextHolder.clear();
        UserContextHolder.clear();
        TenantContextHolder.clear();
    }

    private void setSamePrincipal() {
        TenantContext tenant = new TenantContext();
        tenant.setTenantId(42L);
        TenantContextHolder.set(tenant);
        UserContext user = new UserContext();
        user.setUserId(1001L);
        user.setDeptId(10L);
        user.setTenantId(42L);
        user.setRoles(Set.of("SALES"));
        user.setPermissions(Set.of("customer:read"));
        UserContextHolder.set(user);
    }

    @Test
    @DisplayName("B1：同主体同权限码两次独立调用间有效范围从ALL变为SELF时不得复用旧ALL缓存")
    void b1SamePrincipalAndOperationMustNotReuseStaleAllScopeAfterFirstCallExits() {
        setSamePrincipal();
        AtomicReference<DataScope> effective = new AtomicReference<>(
                DataScope.builder().dimension("all", List.of(true)).build());
        DataScopeResolver resolver = new DataScopeResolver() {
            @Override
            public DataScope resolve() {
                return effective.get();
            }

            @Override
            public DataScope resolve(AuthorizedOperationContext operation) {
                return effective.get();
            }
        };

        // 第一次独立调用解析为 ALL 并正常退出（不手动 clear）
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        List<DataScope> firstScopes = DataScopeContext.resolveActiveScopes(resolver);
        AuthorizedOperationContextHolder.pop();
        assertThat(firstScopes).hasSize(1);
        assertThat(firstScopes.get(0).has("all")).isTrue();

        // 同一线程/用户/租户/部门/角色/权限/操作码均未变化，仅实际数据范围收窄为 SELF
        effective.set(DataScope.builder().dimension("self", List.of(1001L)).build());

        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        List<DataScope> secondScopes = DataScopeContext.resolveActiveScopes(resolver);
        AuthorizedOperationContextHolder.pop();

        assertThat(secondScopes).hasSize(1);
        assertThat(secondScopes.get(0).has("self")).isTrue();
        assertThat(secondScopes.get(0).has("all")).isFalse();
    }

    @Test
    @DisplayName("B2：外层显式ALL不得替内层歧义授权帧消除歧义，无授权依据访问受治理表必须拒绝")
    void b2OuterExplicitScopeMustNotResolveInnerAmbiguityAndMissingBasisMustReject() {
        setSamePrincipal();
        DataScopeResolver resolver = () -> DataScope.builder().dimension("self", List.of(1001L)).build();

        // 1. 外层显式 ALL + 内层歧义操作无绑定依据 -> 必须拒绝
        DataScopeContext.push(DataScope.builder().dimension("all", List.of(true)).build());
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
        try {
            assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(resolver))
                    .isInstanceOf(DataPermissionException.class);
        } finally {
            AuthorizedOperationContextHolder.pop();
            DataScopeContext.pop();
        }

        // 2. 授权操作栈为空且无显式依据 -> 不得通过无参 resolver.resolve() 放行，必须拒绝
        assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(resolver))
                .isInstanceOf(DataPermissionException.class);
    }

    @Test
    @DisplayName("B3：非受治理表必须在数据范围解析之前短路，不触发Resolver且不受歧义或Resolver故障影响")
    void b3NonGovernedTableMustShortCircuitBeforeDataScopeResolution() {
        DataPermissionHandler handler = new DataPermissionHandler(List.of("biz_customers"));
        handler.addRule(new DataPermissionRule() {
            @Override
            public String table() {
                return "biz_customers";
            }

            @Override
            public Predicate predicate(DataScope scope) {
                return Predicate.eq("owner_id", 1001L);
            }
        });
        AtomicInteger calls = new AtomicInteger();
        DataScopeResolver failingResolver = () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("resolver down");
        };
        DataPermissionSqlHandler sqlHandler = new DataPermissionSqlHandler(
                handler, failingResolver, id -> SqlCommandType.SELECT, false);

        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
        try {
            assertThat(sqlHandler.getSqlSegment(new Table("public_dict"), null, "DictMapper.selectList")).isNull();
            assertThat(calls.get()).isZero();
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
    }

    @Test
    @DisplayName("B2-1：多资源域治理体系下未声明resourceDomain的DataScope与ALL不得默认通配多张表")
    void b21UndeclaredDomainScopeMustNotWildcardAcrossMultiDomainSystem() {
        DataPermissionHandler handler = new DataPermissionHandler(List.of("biz_customers", "biz_select_only_docs"));
        handler.addRule(new DataPermissionRule() {
            @Override
            public String table() {
                return "biz_customers";
            }

            @Override
            public String resourceDomain() {
                return "customer";
            }

            @Override
            public Predicate predicate(DataScope scope) {
                if (scope.has("all")) {
                    return Predicate.allowAll();
                }
                return Predicate.in("owner_id", scope.values("ownerIds"));
            }
        });
        handler.addRule(new DataPermissionRule() {
            @Override
            public String table() {
                return "biz_select_only_docs";
            }

            @Override
            public Predicate predicate(DataScope scope) {
                if (scope.has("all")) {
                    return Predicate.allowAll();
                }
                return Predicate.in("owner_id", scope.values("ownerIds"));
            }
        });

        DataScope undeclaredOwner = DataScope.builder().dimension("ownerIds", List.of(1001L)).build();
        DataScope undeclaredAll = DataScope.builder().dimension("all", List.of(true)).build();

        assertThat(handler.buildExpression("biz_customers", undeclaredOwner, SqlCommandType.SELECT, "CustomerMapper.list"))
                .hasToString("1 = 0");
        assertThat(handler.buildExpression("biz_select_only_docs", undeclaredOwner, SqlCommandType.SELECT, "DocMapper.list"))
                .hasToString("1 = 0");
        assertThat(handler.buildExpression("biz_customers", undeclaredAll, SqlCommandType.SELECT, "CustomerMapper.list"))
                .hasToString("1 = 0");
    }

    @Test
    @DisplayName("B2-2：歧义授权帧或无授权任务入口手工压入显式ALL不得绕过可信授权解析")
    void b22AmbiguousFrameAndTaskEntryWithHandcraftedExplicitAllMustReject() {
        setSamePrincipal();
        DataScope handcraftedAll = DataScope.builder()
                .resourceDomain("customer")
                .dimension("all", List.of(true))
                .build();
        DataScopeResolver failingResolver = () -> {
            throw new IllegalStateException("resolver must not be bypassed");
        };

        // 1. 歧义授权帧内仅通过普通 runWithScope 手工压入 ALL -> 必须拒绝（不得绕过可信解析）
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
        try {
            assertThatThrownBy(() -> DataScopeContext.runWithScope(
                    handcraftedAll, () -> DataScopeContext.resolveActiveScopes(failingResolver)))
                    .isInstanceOf(DataPermissionException.class);
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 2. 无授权任务入口仅通过普通 runWithScope 手工压入 ALL -> 必须拒绝
        assertThatThrownBy(() -> DataScopeContext.runWithScope(
                handcraftedAll, () -> DataScopeContext.resolveActiveScopes(failingResolver)))
                .isInstanceOf(DataPermissionException.class);
    }
}
