package com.ycr.framework.data.permission.scope;

import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.propagation.ContextTaskDecorator;
import com.ycr.framework.context.propagation.CoreThreadContextAccessor;
import com.ycr.framework.data.permission.exception.DataPermissionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DataScopeContext 零跨帧缓存（B1）、歧义帧精确绑定与无依据拒绝（B2）、嵌套恢复与线程池复用测试。
 *
 * @author ycr
 */
class DataScopeContextTest {

    @Test
    @DisplayName("同一帧内只允许重复相同依据，拒绝双向切换，退出后允许重新选择")
    void shouldRejectConflictingBasisBeforeEnteringNestedCallback() {
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("self", "all")));
        try {
            for (String outer : List.of("self", "all")) {
                String other = "self".equals(outer) ? "all" : "self";
                DataScopeContext.runWithOperationBasis(outer, () -> {
                    assertThat(DataScopeContext.runWithOperationBasis(" " + outer + " ", () -> 42)).isEqualTo(42);
                    assertThrows(DataPermissionException.class, () ->
                            DataScopeContext.runWithOperationBasis(other, () -> {
                                throw new AssertionError("冲突依据不得进入回调");
                            }));
                    return null;
                });
                assertThat(DataScopeContext.capture()).isNull();
            }
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
    }

    @AfterEach
    void tearDown() {
        DataScopeContext.clear();
        AuthorizedOperationContextHolder.clear();
        TenantContextHolder.clear();
        UserContextHolder.clear();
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
        user.setPermissions(Set.of("customer:read", "customer:update"));
        UserContextHolder.set(user);
    }

    @Test
    @DisplayName("B1：同主体同操作两次独立调用（正常与异常退出后）不调用clear也不得复用旧ALL范围")
    void shouldNeverReuseStaleScopeAcrossIndependentCallsNormalOrExceptional() {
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

        // 1. 第一次独立调用正常退出（不调用 DataScopeContext.clear()）
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        DataScope first = DataScopeContext.get(resolver);
        AuthorizedOperationContextHolder.pop();
        assertTrue(first.has("all"));

        // 仅将解析结果从 ALL 调整为 SELF，租户/用户/部门/角色/权限/操作码均未变化
        effective.set(DataScope.builder().dimension("self", List.of(1001L)).build());
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        DataScope second = DataScopeContext.get(resolver);
        AuthorizedOperationContextHolder.pop();
        assertTrue(second.has("self"));
        assertThat(second.has("all")).isFalse();

        // 2. 第一次调用异常退出后，第二次独立调用同样获取最新有效范围
        effective.set(DataScope.builder().dimension("all", List.of(true)).build());
        assertThrows(IllegalStateException.class, () -> {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
            try {
                assertTrue(DataScopeContext.get(resolver).has("all"));
                throw new IllegalStateException("call-1-boom");
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
        });
        effective.set(DataScope.builder().dimension("self", List.of(1001L)).build());
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        try {
            DataScope afterFailure = DataScopeContext.get(resolver);
            assertTrue(afterFailure.has("self"));
            assertThat(afterFailure.has("all")).isFalse();
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
    }

    @Test
    @DisplayName("B1：同权限码嵌套不得合并调用帧，线程池复用与异步快照均不残留已退出范围")
    void shouldKeepDistinctNestedSamePermissionFramesAndPreventThreadPoolStaleReuse() throws Exception {
        setSamePrincipal();
        AtomicInteger callSeq = new AtomicInteger();
        DataScopeResolver resolver = new DataScopeResolver() {
            @Override
            public DataScope resolve() {
                return DataScope.empty();
            }

            @Override
            public DataScope resolve(AuthorizedOperationContext operation) {
                return DataScope.builder().dimension("seq", List.of(callSeq.incrementAndGet())).build();
            }
        };

        // 1. 相同权限码嵌套：两层保持为两个独立调用帧（size=2，不合并）
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        try {
            List<DataScope> nested = DataScopeContext.resolveActiveScopes(resolver);
            assertEquals(2, nested.size());
        } finally {
            AuthorizedOperationContextHolder.pop();
            AuthorizedOperationContextHolder.pop();
        }

        // 2. 线程池复用同一工作线程：任务1(ALL)完成后，任务2(SELF)不得复用旧范围，且无历史残留
        AtomicReference<DataScope> dynamicScope = new AtomicReference<>(
                DataScope.builder().dimension("all", List.of(true)).build());
        DataScopeResolver dynamicResolver = new DataScopeResolver() {
            @Override
            public DataScope resolve() {
                return dynamicScope.get();
            }

            @Override
            public DataScope resolve(AuthorizedOperationContext operation) {
                return dynamicScope.get();
            }
        };

        ContextTaskDecorator decorator = new ContextTaskDecorator(List.of(
                new CoreThreadContextAccessor(),
                new DataScopeThreadContextAccessor()));
        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        try {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
            Runnable task1 = decorator.decorate(() -> {
                List<DataScope> s1 = DataScopeContext.resolveActiveScopes(dynamicResolver);
                assertThat(s1).hasSize(1);
                assertThat(s1.get(0).has("all")).isTrue();
            });
            AuthorizedOperationContextHolder.pop();
            singleWorker.submit(task1).get(5, TimeUnit.SECONDS);

            // 任务1退出后捕获快照必须为空（不残留已结束帧或历史范围）
            assertThat(DataScopeContext.capture()).isNull();

            // 工作线程上任务2在范围收窄为 SELF 后执行
            dynamicScope.set(DataScope.builder().dimension("self", List.of(1001L)).build());
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
            Runnable task2 = decorator.decorate(() -> {
                List<DataScope> s2 = DataScopeContext.resolveActiveScopes(dynamicResolver);
                assertThat(s2).hasSize(1);
                assertThat(s2.get(0).has("self")).isTrue();
                assertThat(s2.get(0).has("all")).isFalse();
            });
            AuthorizedOperationContextHolder.pop();
            singleWorker.submit(task2).get(5, TimeUnit.SECONDS);

            // 工作线程空闲时无任何残余帧（直接调用受治理范围解析必拒）
            singleWorker.submit(() -> assertThrows(DataPermissionException.class,
                    () -> DataScopeContext.resolveActiveScopes(dynamicResolver))).get(5, TimeUnit.SECONDS);
        } finally {
            singleWorker.shutdownNow();
        }
    }

    @Test
    @DisplayName("B2：歧义授权帧必须精确绑定到当前帧，外层显式ALL/SELF或内层显式范围均不得越帧消除歧义")
    void shouldRequireExactFrameBoundExplicitScopeForEachAmbiguousFrame() {
        setSamePrincipal();
        DataScopeResolver resolver = new DataScopeResolver() {
            @Override
            public DataScope resolve() {
                return DataScope.builder().dimension("legacy", List.of(1L)).build();
            }

            @Override
            public DataScope resolve(AuthorizedOperationContext operation) {
                return DataScope.builder().dimension(operation.permissionCode(), List.of(1001L)).build();
            }
        };
        DataScope allExplicit = DataScope.builder().dimension("all", List.of(true)).build();
        DataScope selfExplicit = DataScope.builder().dimension("self", List.of(1001L)).build();
        DataScope deptExplicit = DataScope.builder().dimension("dept", List.of(10L)).build();

        // 1. 无授权依据的任务入口（栈空 + 无显式依据）-> 拒绝
        assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(resolver))
                .isInstanceOf(DataPermissionException.class);
        assertThatThrownBy(() -> DataScopeContext.get(resolver))
                .isInstanceOf(DataPermissionException.class);

        // 2. Any 权限，无显式依据 -> 拒绝
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
        try {
            assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(resolver))
                    .isInstanceOf(DataPermissionException.class);
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 3. 外层显式 ALL + 内层 Any 无依据 -> 拒绝
        DataScopeContext.runWithScope(allExplicit, () -> {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
            try {
                assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(resolver))
                        .isInstanceOf(DataPermissionException.class);
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
            return null;
        });

        // 4. 外层显式 SELF + 内层 Any 无依据 -> 拒绝
        DataScopeContext.runWithScope(selfExplicit, () -> {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
            try {
                assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(resolver))
                        .isInstanceOf(DataPermissionException.class);
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
            return null;
        });

        // 5. 外层 Any 无依据 + 内层唯一操作并绑定显式范围 -> 不能反向解除外层歧义，必须拒绝
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
        try {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
            try {
                DataScopeContext.runWithScope(selfExplicit, () -> {
                    assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(resolver))
                            .isInstanceOf(DataPermissionException.class);
                    return null;
                });
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 6. 两层歧义，仅内层具有明确依据 -> 外层歧义仍未消除，必须拒绝
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:read")));
        try {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:read")));
            try {
                DataScopeContext.runWithOperationBasis("customer:read", () -> {
                    assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(trustedResolver(resolver)))
                            .isInstanceOf(DataPermissionException.class);
                    return null;
                });
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 7. 外层唯一操作 + 内层歧义帧具有可信授权依据 -> 正常执行并保留外层约束（两者均参与交集）
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:export"));
        try {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:read")));
            try {
                List<DataScope> active = DataScopeContext.runWithOperationBasis("customer:read",
                        () -> DataScopeContext.resolveActiveScopes(trustedResolver(resolver)));
                assertThat(active).hasSize(2);
                assertThat(active.get(0).has("customer:export")).isTrue();
                assertThat(active.get(1).has("trusted-ambiguous-customer:read")).isTrue();
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
    }

    @Test
    @DisplayName("B2-2：严格区分可信授权依据与普通附加收窄范围（全17项反例闭环）")
    void shouldStrictlySeparateTrustedAuthorizationBasisFromOrdinaryNarrowingScope() {
        setSamePrincipal();
        DataScope selfScope = DataScope.builder().resourceDomain("customer").dimension("self", List.of(1001L)).build();
        DataScope deptScope = DataScope.builder().resourceDomain("customer").dimension("dept", List.of(10L)).build();
        DataScope allScope = DataScope.builder().resourceDomain("customer").dimension("all", List.of(true)).build();

        DataScopeResolver trustedPolicy = new DataScopeResolver() {
            @Override
            public DataScope resolve() {
                return DataScope.empty();
            }

            @Override
            public DataScope resolve(AuthorizedOperationContext operation) {
                return switch (operation.permissionCode()) {
                    case "customer:self" -> selfScope;
                    case "customer:all" -> allScope;
                    default -> DataScope.empty();
                };
            }

            @Override
            public DataScope resolveAmbiguous(AuthorizedOperationContext operation, String authorityKey) {
                if ("customer:self".equals(authorityKey) && operation.hasGrantedPermission("customer:self")) {
                    return selfScope;
                }
                if ("customer:all".equals(authorityKey) && operation.hasGrantedPermission("customer:all")) {
                    return allScope;
                }
                return null;
            }

            @Override
            public DataScope resolveTaskScope(String taskAuthorityKey) {
                if ("nightly-customer-sync".equals(taskAuthorityKey)) {
                    return deptScope;
                }
                return null;
            }
        };

        // 1-3. 唯一权限 + 普通手工附加范围：手工 ALL 不放宽 SELF，手工 DEPT 收窄 SELF，手工 SELF 收窄 ALL
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:self"));
        try {
            List<DataScope> selfPlusAll = DataScopeContext.runWithScope(allScope,
                    () -> DataScopeContext.resolveActiveScopes(trustedPolicy));
            assertThat(selfPlusAll).containsExactly(selfScope, allScope);

            List<DataScope> selfPlusDept = DataScopeContext.runWithScope(deptScope,
                    () -> DataScopeContext.resolveActiveScopes(trustedPolicy));
            assertThat(selfPlusDept).containsExactly(selfScope, deptScope);
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:all"));
        try {
            List<DataScope> allPlusSelf = DataScopeContext.runWithScope(selfScope,
                    () -> DataScopeContext.resolveActiveScopes(trustedPolicy));
            assertThat(allPlusSelf).containsExactly(allScope, selfScope);
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 4-5. Any 仅满足 SELF 权限 + 手工 ALL/DEPT，无可信依据 -> 必须拒绝
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:self")));
        try {
            assertThatThrownBy(() -> DataScopeContext.runWithScope(allScope,
                    () -> DataScopeContext.resolveActiveScopes(trustedPolicy)))
                    .isInstanceOf(DataPermissionException.class);
            assertThatThrownBy(() -> DataScopeContext.runWithScope(deptScope,
                    () -> DataScopeContext.resolveActiveScopes(trustedPolicy)))
                    .isInstanceOf(DataPermissionException.class);

            // 6-7. Any 当前帧有可信 SELF 依据 + 手工 ALL/DEPT -> 可信 SELF 始终保留，手工仅收窄
            List<DataScope> anySelfPlusAll = DataScopeContext.runWithOperationBasis("customer:self",
                    () -> DataScopeContext.runWithScope(allScope,
                            () -> DataScopeContext.resolveActiveScopes(trustedPolicy)));
            assertThat(anySelfPlusAll).containsExactly(selfScope, allScope);

            List<DataScope> anySelfPlusDept = DataScopeContext.runWithOperationBasis("customer:self",
                    () -> DataScopeContext.runWithScope(deptScope,
                            () -> DataScopeContext.resolveActiveScopes(trustedPolicy)));
            assertThat(anySelfPlusDept).containsExactly(selfScope, deptScope);

            // 16. 非当前主体已授权的权限码（customer:all 不在 grantedPermissions）被作为依据 -> 拒绝
            assertThatThrownBy(() -> DataScopeContext.runWithOperationBasis("customer:all",
                    () -> DataScopeContext.resolveActiveScopes(trustedPolicy)))
                    .isInstanceOf(DataPermissionException.class);
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 8. 外层 SELF + 内层可信 ALL -> 外层 SELF 与内层 ALL 同时保留，交集仍为 SELF
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:self"));
        try {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:all")));
            try {
                List<DataScope> outerSelfInnerAll = DataScopeContext.runWithOperationBasis("customer:all",
                        () -> DataScopeContext.resolveActiveScopes(trustedPolicy));
                assertThat(outerSelfInnerAll).containsExactly(selfScope, allScope);
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 不同 Any 帧分别声明依据，内层未声明时不能借用外层，声明后仍保留外层约束。
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:self")));
        try {
            DataScopeContext.runWithOperationBasis("customer:self", () -> {
                AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:all")));
                try {
                    assertThatThrownBy(() -> DataScopeContext.resolveActiveScopes(trustedPolicy))
                            .isInstanceOf(DataPermissionException.class);
                    assertThat(DataScopeContext.runWithOperationBasis("customer:all",
                            () -> DataScopeContext.resolveActiveScopes(trustedPolicy)))
                            .containsExactly(selfScope, allScope);
                } finally {
                    AuthorizedOperationContextHolder.pop();
                }
                assertThat(DataScopeContext.resolveActiveScopes(trustedPolicy)).containsExactly(selfScope);
                return null;
            });
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 11-12. 无授权任务入口 + 手工 ALL 或 SELF -> 必须拒绝
        assertThatThrownBy(() -> DataScopeContext.runWithScope(allScope,
                () -> DataScopeContext.resolveActiveScopes(trustedPolicy)))
                .isInstanceOf(DataPermissionException.class);
        assertThatThrownBy(() -> DataScopeContext.runWithScope(selfScope,
                () -> DataScopeContext.resolveActiveScopes(trustedPolicy)))
                .isInstanceOf(DataPermissionException.class);

        // 13. 合法任务入口具有可信任务授权依据 -> 按实际授权范围执行（且允许再叠加普通收窄）
        List<DataScope> legitTaskScopes = DataScopeContext.runWithTaskAuthority("nightly-customer-sync",
                () -> DataScopeContext.resolveActiveScopes(trustedPolicy));
        assertThat(legitTaskScopes).containsExactly(deptScope);
        List<DataScope> narrowedTaskScopes = DataScopeContext.runWithTaskAuthority("nightly-customer-sync",
                () -> DataScopeContext.runWithScope(selfScope,
                        () -> DataScopeContext.resolveActiveScopes(trustedPolicy)));
        assertThat(narrowedTaskScopes).containsExactly(deptScope, selfScope);
        // 未授权任务标识 -> 拒绝
        assertThatThrownBy(() -> DataScopeContext.runWithTaskAuthority("unknown-task",
                () -> DataScopeContext.resolveActiveScopes(trustedPolicy)))
                .isInstanceOf(DataPermissionException.class);

        // 14-15. 可信解析器返回空范围/null 或抛异常 -> 拒绝/中止，绝不回退到手工范围
        DataScopeResolver emptyAmbiguousResolver = new DataScopeResolver() {
            @Override public DataScope resolve() { return DataScope.empty(); }
            @Override public DataScope resolveAmbiguous(AuthorizedOperationContext op, String key) { return DataScope.empty(); }
            @Override public DataScope resolveTaskScope(String key) { return DataScope.empty(); }
        };
        DataScopeResolver throwingAmbiguousResolver = new DataScopeResolver() {
            @Override public DataScope resolve() { throw new IllegalStateException("resolver down"); }
            @Override public DataScope resolveAmbiguous(AuthorizedOperationContext op, String key) { throw new IllegalStateException("ambiguous down"); }
            @Override public DataScope resolveTaskScope(String key) { throw new IllegalStateException("task down"); }
        };
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:self")));
        try {
            assertThatThrownBy(() -> DataScopeContext.runWithOperationBasis("customer:self",
                    () -> DataScopeContext.runWithScope(allScope,
                            () -> DataScopeContext.resolveActiveScopes(emptyAmbiguousResolver))))
                    .isInstanceOf(DataPermissionException.class);
            assertThatThrownBy(() -> DataScopeContext.runWithOperationBasis("customer:self",
                    () -> DataScopeContext.runWithScope(allScope,
                            () -> DataScopeContext.resolveActiveScopes(throwingAmbiguousResolver))))
                    .isInstanceOf(DataPermissionException.class);
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
        assertThatThrownBy(() -> DataScopeContext.runWithTaskAuthority("nightly-customer-sync",
                () -> DataScopeContext.runWithScope(allScope,
                        () -> DataScopeContext.resolveActiveScopes(emptyAmbiguousResolver))))
                .isInstanceOf(DataPermissionException.class);
        assertThatThrownBy(() -> DataScopeContext.runWithTaskAuthority("nightly-customer-sync",
                () -> DataScopeContext.runWithScope(allScope,
                        () -> DataScopeContext.resolveActiveScopes(throwingAmbiguousResolver))))
                .isInstanceOf(DataPermissionException.class);
    }

    private DataScopeResolver trustedResolver(DataScopeResolver base) {
        return new DataScopeResolver() {
            @Override
            public DataScope resolve() {
                return base.resolve();
            }

            @Override
            public DataScope resolve(AuthorizedOperationContext operation) {
                return base.resolve(operation);
            }

            @Override
            public DataScope resolveAmbiguous(AuthorizedOperationContext operation, String authorityKey) {
                if (authorityKey != null && operation.hasGrantedPermission(authorityKey)) {
                    return DataScope.builder().dimension("trusted-ambiguous-" + authorityKey, List.of(10L)).build();
                }
                return null;
            }
        };
    }

    @Test
    @DisplayName("B2：旧无参Resolver在合法授权帧内兼容工作，resolver异常包装为DataPermissionException，异常退出恢复父帧")
    void shouldSupportLegacyResolverWithinAuthorizedFrameAndRestoreOnException() {
        setSamePrincipal();
        DataScopeResolver legacyResolver = () -> DataScope.builder().dimension("dept", List.of(10L)).build();

        // 合法授权帧内：兼容无参 Resolver
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        try {
            List<DataScope> scopes = DataScopeContext.resolveActiveScopes(legacyResolver);
            assertThat(scopes).hasSize(1);
            assertEquals(List.of(10L), scopes.get(0).values("dept"));
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // resolver 异常包装为 DataPermissionException
        DataScopeResolver failing = () -> {
            throw new IllegalStateException("远程取数失败");
        };
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        try {
            assertThrows(DataPermissionException.class, () -> DataScopeContext.get(failing));
        } finally {
            AuthorizedOperationContextHolder.pop();
        }

        // 合法授权帧内显式附加收窄范围异常退出后恢复父帧
        DataScope outerNarrow = DataScope.builder().dimension("self", List.of(1L)).build();
        DataScope innerNarrow = DataScope.builder().dimension("extra", List.of(2L)).build();
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        try {
            DataScopeContext.push(outerNarrow);
            try {
                assertThrows(IllegalStateException.class, () -> DataScopeContext.runWithScope(innerNarrow, () -> {
                    assertEquals(3, DataScopeContext.resolveActiveScopes(legacyResolver).size());
                    throw new IllegalStateException("boom");
                }));
                List<DataScope> restored = DataScopeContext.resolveActiveScopes(legacyResolver);
                assertEquals(2, restored.size());
                assertTrue(restored.get(0).has("dept"));
                assertTrue(restored.get(1).has("self"));
            } finally {
                DataScopeContext.pop();
            }
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
    }
}
