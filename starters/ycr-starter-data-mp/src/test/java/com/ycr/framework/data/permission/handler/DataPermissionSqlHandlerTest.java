package com.ycr.framework.data.permission.handler;

import com.baomidou.mybatisplus.extension.plugins.inner.DataPermissionInterceptor;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.data.permission.exception.DataPermissionException;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.CommandTypeResolver;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import com.ycr.framework.data.permission.scope.DataScopeResolver;
import org.apache.ibatis.mapping.SqlCommandType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DataPermissionSqlHandler 与 MyBatis-Plus 拦截器集成测试（SELECT/UPDATE/DELETE 真实改写与 fail-closed）。
 *
 * @author ycr
 */
class DataPermissionSqlHandlerTest {

    @BeforeEach
    void setUp() {
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("order:access"));
    }

    @AfterEach
    void tearDown() {
        DataScopeContext.clear();
        AuthorizedOperationContextHolder.clear();
    }

    private final DataScopeResolver resolver = () ->
            DataScope.builder().dimension("factory", List.of(1, 2)).build();

    private DataPermissionRule rule(Set<SqlCommandType> cmds, Function<DataScope, Predicate> fn) {
        return new DataPermissionRule() {
            @Override public String table() { return "biz_order"; }
            @Override public Predicate predicate(DataScope scope) { return fn.apply(scope); }
            @Override public Set<SqlCommandType> commands() { return cmds; }
        };
    }

    private DataPermissionInterceptor interceptor(CommandTypeResolver cmdResolver, DataPermissionRule rule) {
        DataPermissionHandler registry = new DataPermissionHandler(List.of("biz_order"));
        registry.addRule(rule);
        return new DataPermissionInterceptor(
                new DataPermissionSqlHandler(registry, resolver, cmdResolver, false));
    }

    @Test
    @DisplayName("SELECT_追加权限条件")
    void shouldMatchExpectedBehavior001() {
        DataPermissionInterceptor it = interceptor(id -> SqlCommandType.SELECT,
                rule(EnumSet.allOf(SqlCommandType.class), s -> Predicate.in("factory_id", s.values("factory"))));
        String sql = it.parserSingle("SELECT * FROM biz_order WHERE status = 1", "m");
        assertTrue(sql.contains("status = 1"));
        assertTrue(sql.contains("factory_id IN (1, 2)"));
    }

    @Test
    @DisplayName("UPDATE_追加权限条件")
    void shouldMatchExpectedBehavior002() {
        DataPermissionInterceptor it = interceptor(id -> SqlCommandType.UPDATE,
                rule(EnumSet.allOf(SqlCommandType.class), s -> Predicate.in("factory_id", s.values("factory"))));
        String sql = it.parserSingle("UPDATE biz_order SET status = 2 WHERE id = 5", "m");
        assertTrue(sql.contains("factory_id IN (1, 2)"), sql);
    }

    @Test
    @DisplayName("DELETE_追加权限条件")
    void shouldMatchExpectedBehavior003() {
        DataPermissionInterceptor it = interceptor(id -> SqlCommandType.DELETE,
                rule(EnumSet.allOf(SqlCommandType.class), s -> Predicate.in("factory_id", s.values("factory"))));
        String sql = it.parserSingle("DELETE FROM biz_order WHERE id = 5", "m");
        assertTrue(sql.contains("factory_id IN (1, 2)"), sql);
    }

    @Test
    @DisplayName("V1.1.1修订：受治理表仅有SELECT规则时UPDATE必须追加1=0拒绝写操作")
    void shouldFailClosedUpdateWhenGovernedTableOnlyHasSelectRule() {
        DataPermissionInterceptor it = interceptor(id -> SqlCommandType.UPDATE,
                rule(EnumSet.of(SqlCommandType.SELECT), s -> Predicate.in("factory_id", List.of(1))));
        String sql = it.parserSingle("UPDATE biz_order SET status = 2 WHERE id = 5", "m");
        assertTrue(sql.contains("1 = 0"), sql);
    }

    @Test
    @DisplayName("resolver异常_抛DataPermissionException")
    void shouldMatchExpectedBehavior005() {
        DataScopeResolver bad = () -> {
            throw new IllegalStateException("down");
        };
        DataPermissionHandler registry = new DataPermissionHandler(List.of("biz_order"));
        registry.addRule(rule(EnumSet.allOf(SqlCommandType.class), s -> Predicate.in("factory_id", List.of(1))));
        DataPermissionInterceptor it = new DataPermissionInterceptor(
                new DataPermissionSqlHandler(registry, bad, id -> SqlCommandType.SELECT, false));
        assertThrows(DataPermissionException.class,
                () -> it.parserSingle("SELECT * FROM biz_order", "m"));
    }

    @Test
    @DisplayName("B3：非受治理表不触发Resolver，歧义或Resolver故障下仍放行，受治理表同条件下拒绝")
    void nonGovernedTableShouldShortCircuitBeforeResolverWhileGovernedTableStillRejects() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        DataScopeResolver failing = () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("resolver down");
        };
        DataPermissionHandler registry = new DataPermissionHandler(List.of("biz_order"));
        registry.addRule(rule(EnumSet.allOf(SqlCommandType.class), s -> Predicate.in("factory_id", List.of(1))));
        DataPermissionInterceptor it = new DataPermissionInterceptor(
                new DataPermissionSqlHandler(registry, failing, id -> SqlCommandType.SELECT, false));

        // 1. 歧义操作 + Resolver 抛异常 -> 非受治理表（带反引号与普通表名）正常放行，Resolver 调用次数为 0
        AuthorizedOperationContextHolder.clear();
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
        String publicSql = it.parserSingle("SELECT * FROM `public_dict` WHERE code = 'A'", "m");
        assertTrue(publicSql.contains("public_dict") && !publicSql.contains("1 = 0"), publicSql);
        assertTrue(calls.get() == 0);

        // 2. 相同条件下访问受治理表 -> 拒绝抛出 DataPermissionException
        assertThrows(DataPermissionException.class,
                () -> it.parserSingle("SELECT * FROM biz_order WHERE id = 1", "m"));

        // 3. 无任何授权依据（空栈） -> 非受治理表仍放行，受治理表拒绝
        AuthorizedOperationContextHolder.clear();
        String noAuthPublicSql = it.parserSingle("SELECT * FROM public_dict", "m");
        assertTrue(noAuthPublicSql.contains("public_dict") && !noAuthPublicSql.contains("1 = 0"), noAuthPublicSql);
        assertTrue(calls.get() == 0);
        assertThrows(DataPermissionException.class,
                () -> it.parserSingle("SELECT * FROM biz_order", "m"));
    }
}
