package com.ycr.framework.data.permission.handler;

import com.ycr.framework.data.permission.exception.DataPermissionException;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.DataScope;
import net.sf.jsqlparser.expression.Expression;
import org.apache.ibatis.mapping.SqlCommandType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DataPermissionHandler 结构化谓词代数、多帧交集与受治理表 fail-closed 契约测试。
 *
 * @author ycr
 */
class DataPermissionHandlerTest {

    private DataPermissionRule rule(String table, Function<DataScope, Predicate> fn) {
        return rule(table, EnumSet.of(SqlCommandType.SELECT, SqlCommandType.UPDATE, SqlCommandType.DELETE), fn);
    }

    private DataPermissionRule rule(String table, Set<SqlCommandType> cmds, Function<DataScope, Predicate> fn) {
        return new DataPermissionRule() {
            @Override public String table() { return table; }
            @Override public Predicate predicate(DataScope scope) { return fn.apply(scope); }
            @Override public Set<SqlCommandType> commands() { return cmds; }
        };
    }

    private DataPermissionHandler handlerWith(DataPermissionRule... rules) {
        DataPermissionHandler h = new DataPermissionHandler();
        for (DataPermissionRule r : rules) {
            h.addRule(r);
        }
        return h;
    }

    private final DataScope scope = DataScope.builder()
            .dimension("factory", List.of(1, 2)).dimension("brand", List.of(9)).build();

    @Test
    @DisplayName("Column谓词渲染为IN条件并支持表别名限定")
    void shouldRenderColumnPredicateWithOptionalTableAlias() {
        DataPermissionHandler h = handlerWith(rule("biz_order", s -> Predicate.in("factory_id", s.values("factory"))));
        Expression plain = h.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m");
        assertEquals("factory_id IN (1, 2)", plain.toString());

        Expression aliased = h.buildExpression("biz_order", "o", List.of(scope), SqlCommandType.SELECT, "m");
        assertEquals("o.factory_id IN (1, 2)", aliased.toString());
    }

    @Test
    @DisplayName("同表多规则AND合并")
    void shouldCombineMultipleRulesWithAnd() {
        DataPermissionHandler h = handlerWith(
                rule("biz_order", s -> Predicate.in("factory_id", s.values("factory"))),
                rule("biz_order", s -> Predicate.in("brand_id", s.values("brand"))));
        Expression e = h.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m");
        assertEquals("factory_id IN (1, 2) AND brand_id IN (9)", e.toString());
    }

    @Test
    @DisplayName("Deny渲染为1等于0且受治理表全Skip也必须fail_closed")
    void shouldRenderDenyAndAllSkipAsFailClosed() {
        DataPermissionHandler denyHandler = handlerWith(rule("biz_order", s -> Predicate.deny()));
        assertEquals("1 = 0", denyHandler.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());

        DataPermissionHandler skipHandler = handlerWith(rule("biz_order", s -> Predicate.skip()));
        assertEquals("1 = 0", skipHandler.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());
    }

    @Test
    @DisplayName("非受治理表不改写返回null")
    void shouldReturnNullForNonGovernedTable() {
        DataPermissionHandler h = handlerWith(rule("biz_order", s -> Predicate.skip()));
        assertNull(h.buildExpression("other_table", scope, SqlCommandType.SELECT, "m"));
    }

    @Test
    @DisplayName("V1.1.1修订：受治理表在当前命令或Mapper无匹配规则时必须fail_closed拒绝")
    void shouldFailClosedWhenGovernedTableHasNoMatchingCommandOrMapper() {
        DataPermissionHandler cmdMismatch = handlerWith(
                rule("biz_order", EnumSet.of(SqlCommandType.SELECT), s -> Predicate.in("factory_id", List.of(1))));
        Expression updateExpr = cmdMismatch.buildExpression("biz_order", scope, SqlCommandType.UPDATE, "m.update");
        assertNotNull(updateExpr);
        assertEquals("1 = 0", updateExpr.toString());
        Expression deleteExpr = cmdMismatch.buildExpression("biz_order", scope, SqlCommandType.DELETE, "m.delete");
        assertNotNull(deleteExpr);
        assertEquals("1 = 0", deleteExpr.toString());

        DataPermissionHandler mapperMismatch = new DataPermissionHandler(List.of("biz_order"));
        mapperMismatch.addRule(new DataPermissionRule() {
            @Override public String table() { return "biz_order"; }
            @Override public Predicate predicate(DataScope s) { return Predicate.eq("owner_id", 1L); }
            @Override public boolean appliesTo(String mappedStatementId) { return "allowed.ms".equals(mappedStatementId); }
        });
        assertEquals("1 = 0", mapperMismatch.buildExpression("biz_order", scope, SqlCommandType.SELECT, "other.ms").toString());
        assertEquals("owner_id = 1", mapperMismatch.buildExpression("biz_order", scope, SqlCommandType.SELECT, "allowed.ms").toString());
    }

    @Test
    @DisplayName("结构化AND与OR真值表：ALLOW_ALL、DENY、SKIP、空集及多层嵌套均符合代数契约")
    void shouldEvaluateStructuredAndOrAlgebraCorrectly() {
        // 1. OR 中保留显式分组：(owner_id = 1001 OR dept_id = 10)
        DataPermissionHandler orHandler = handlerWith(rule("biz_order",
                s -> Predicate.or(Predicate.eq("owner_id", 1001L), Predicate.eq("dept_id", 10L))));
        assertEquals("(owner_id = 1001 OR dept_id = 10)",
                orHandler.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());

        // 2. AND + ALLOW_ALL：保留其他有效条件
        DataPermissionHandler andAllowAll = handlerWith(rule("biz_order",
                s -> Predicate.and(Predicate.allowAll(), Predicate.eq("owner_id", 1001L), Predicate.skip())));
        assertEquals("owner_id = 1001",
                andAllowAll.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());

        // 3. AND + DENY：当前交集拒绝（即使同组含 ALLOW_ALL）
        DataPermissionHandler andDeny = handlerWith(rule("biz_order",
                s -> Predicate.and(Predicate.allowAll(), Predicate.eq("owner_id", 1001L), Predicate.deny())));
        assertEquals("1 = 0",
                andDeny.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());

        // 4. OR + ALLOW_ALL：当前并集成立（仅放开当前层行权限，不生成 1=1 Raw）
        DataPermissionHandler orAllowAll = handlerWith(rule("biz_order",
                s -> Predicate.or(Predicate.deny(), Predicate.eq("owner_id", 1001L), Predicate.allowAll())));
        assertNull(orAllowAll.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m"));

        // 5. OR + DENY + 条件：DENY 不抹掉其他有效分支
        DataPermissionHandler orDenyWithCond = handlerWith(rule("biz_order",
                s -> Predicate.or(Predicate.deny(), Predicate.skip(), Predicate.eq("dept_id", 10L))));
        assertEquals("dept_id = 10",
                orDenyWithCond.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());

        // 6. OR 全 SKIP / 空集合 / DENY + SKIP -> 受治理表 fail-closed
        DataPermissionHandler emptyAnd = handlerWith(rule("biz_order", s -> Predicate.and(List.of())));
        assertEquals("1 = 0", emptyAnd.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());
        DataPermissionHandler emptyOr = handlerWith(rule("biz_order", s -> Predicate.or(List.of())));
        assertEquals("1 = 0", emptyOr.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());
        DataPermissionHandler denyAndSkipOr = handlerWith(rule("biz_order", s -> Predicate.or(Predicate.deny(), Predicate.skip())));
        assertEquals("1 = 0", denyAndSkipOr.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());

        // 7. 多层嵌套 AND(OR(a, b), OR(c, d)) 保留分组优先级
        DataPermissionHandler nested = handlerWith(rule("biz_order", s -> Predicate.and(
                Predicate.or(Predicate.eq("owner_id", 1001L), Predicate.eq("dept_id", 10L)),
                Predicate.or(Predicate.eq("region", "east"), Predicate.eq("region", "west")))));
        assertEquals("(owner_id = 1001 OR dept_id = 10) AND (region = 'east' OR region = 'west')",
                nested.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());
    }

    @Test
    @DisplayName("多活动调用帧交集：外层SELF与内层ALLOW_ALL保持SELF，外层SKIP缺失映射拒绝")
    void shouldIntersectMultipleActiveFramesWithoutWeakeningOuterScope() {
        DataPermissionHandler handler = new DataPermissionHandler(List.of("biz_customer"));
        handler.addRule(new DataPermissionRule() {
            @Override
            public String table() {
                return "biz_customer";
            }

            @Override
            public Predicate predicate(DataScope s) {
                if (s.has("all")) {
                    return Predicate.allowAll();
                }
                if (s.has("self")) {
                    return Predicate.in("owner_id", s.values("self"));
                }
                if (s.has("dept")) {
                    return Predicate.in("dept_id", s.values("dept"));
                }
                return Predicate.skip();
            }
        });

        DataScope self = DataScope.builder().dimension("self", List.of(1001L)).build();
        DataScope dept = DataScope.builder().dimension("dept", List.of(10L)).build();
        DataScope all = DataScope.builder().dimension("all", List.of(true)).build();
        DataScope foreignDomain = DataScope.builder().dimension("otherDomain", List.of(99L)).build();

        // 外层 SELF + 内层 ALLOW_ALL -> SELF
        assertEquals("owner_id IN (1001)",
                handler.buildExpression("biz_customer", null, List.of(self, all), SqlCommandType.SELECT, "m").toString());
        // 外层 ALLOW_ALL + 内层 SELF -> SELF
        assertEquals("owner_id IN (1001)",
                handler.buildExpression("biz_customer", null, List.of(all, self), SqlCommandType.SELECT, "m").toString());
        // 外层 SELF + 内层 DEPT -> SELF AND DEPT
        assertEquals("owner_id IN (1001) AND dept_id IN (10)",
                handler.buildExpression("biz_customer", null, List.of(self, dept), SqlCommandType.SELECT, "m").toString());
        // 双层均 ALLOW_ALL -> null（不追加行范围，保留租户和原 WHERE）
        assertNull(handler.buildExpression("biz_customer", null, List.of(all, all), SqlCommandType.SELECT, "m"));
        // 外层不同资源域返回 SKIP + 内层 SELF -> fail-closed 1 = 0
        assertEquals("1 = 0",
                handler.buildExpression("biz_customer", null, List.of(foreignDomain, self), SqlCommandType.SELECT, "m").toString());
    }

    @Test
    @DisplayName("B2：不同资源域即使维度同名（ownerIds）缺少显式映射也必须拒绝，具备合法业务映射则保留约束")
    void shouldRejectForeignResourceDomainWithSameDimensionNameUnlessExplicitlyMapped() {
        DataScope orderScopeWithSameDimensionName = DataScope.builder()
                .resourceDomain("order")
                .dimension("ownerIds", List.of(1001L))
                .build();
        DataScope customerScope = DataScope.builder()
                .resourceDomain("customer")
                .dimension("ownerIds", List.of(1001L))
                .build();

        // 1. 缺少跨资源域映射：即使 order 范围与 customer 规则都用 ownerIds 维度名，仍必须拒绝
        DataPermissionHandler unmappedHandler = new DataPermissionHandler(List.of("biz_customer"));
        unmappedHandler.addRule(new DataPermissionRule() {
            @Override public String table() { return "biz_customer"; }
            @Override public String resourceDomain() { return "customer"; }
            @Override public Predicate predicate(DataScope s) { return Predicate.in("owner_id", s.values("ownerIds")); }
        });
        assertEquals("1 = 0",
                unmappedHandler.buildExpression("biz_customer", null,
                        List.of(orderScopeWithSameDimensionName, customerScope), SqlCommandType.SELECT, "m").toString());

        // 2. 规则声明合法跨资源域映射：保留外层映射约束并与内层交集
        DataPermissionHandler mappedHandler = new DataPermissionHandler(List.of("biz_customer"));
        mappedHandler.addRule(new DataPermissionRule() {
            @Override public String table() { return "biz_customer"; }
            @Override public String resourceDomain() { return "customer"; }
            @Override public Predicate predicate(DataScope s) { return Predicate.in("owner_id", s.values("ownerIds")); }
            @Override public Predicate mapForeignDomainPredicate(DataScope foreignScope) {
                if ("order".equals(foreignScope.resourceDomain())) {
                    return Predicate.in("id", List.of(1L, 5L));
                }
                return Predicate.deny();
            }
        });
        assertEquals("id IN (1, 5) AND owner_id IN (1001)",
                mappedHandler.buildExpression("biz_customer", null,
                        List.of(orderScopeWithSameDimensionName, customerScope), SqlCommandType.SELECT, "m").toString());
    }

    @Test
    @DisplayName("Raw谓词解析失败与非法列名应抛出DataPermissionException中止查询")
    void shouldAbortOnInvalidColumnOrMalformedRawSql() {
        DataPermissionHandler badCol = handlerWith(rule("biz_order", s -> Predicate.eq("owner_id = 1 OR 1=1 --", 1)));
        assertThrows(DataPermissionException.class,
                () -> badCol.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m"));

        DataPermissionHandler badRaw = handlerWith(rule("biz_order", s -> new Predicate.Raw("SELECT (((invalid")));
        assertThrows(DataPermissionException.class,
                () -> badRaw.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m"));

        DataPermissionHandler validRaw = handlerWith(rule("biz_order", s -> new Predicate.Raw("factory_id = 5")));
        assertEquals("factory_id = 5",
                validRaw.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());
    }

    @Test
    @DisplayName("字符串值转义渲染且未知SQL命令时fail_closed")
    void shouldEscapeStringValuesAndDenyUnknownCommand() {
        DataPermissionHandler escaped = handlerWith(rule("biz_order", s -> Predicate.in("code", List.of("A", "B'x"))));
        assertEquals("code IN ('A', 'B''x')",
                escaped.buildExpression("biz_order", scope, SqlCommandType.SELECT, "m").toString());

        DataPermissionHandler handler = new DataPermissionHandler(List.of("biz_order"));
        handler.addRule(rule("biz_order", s -> Predicate.in("factory_id", List.of(1))));
        Expression expression = handler.buildExpression("biz_order", scope, SqlCommandType.UNKNOWN, "missing");
        assertTrue(expression != null && "1 = 0".equals(expression.toString()));
    }

    @Test
    @DisplayName("B2-1：单域含多表兼容未声明域，多资源域体系未声明/空白域与未声明ALL一律拒绝且外层缺失域不可被内层掩盖")
    void shouldEnforceSingleDomainCompatibilityAndMultiDomainFailClosedContract() {
        DataScope undeclaredOwner = DataScope.builder().dimension("ownerIds", List.of(1001L)).build();
        DataScope undeclaredAll = DataScope.builder().dimension("all", List.of(true)).build();
        DataScope blankDomainOwner = DataScope.builder()
                .resourceDomain("   ").dimension("ownerIds", List.of(1001L)).build();
        DataScope quotedEmptyDomain = DataScope.builder()
                .resourceDomain("` \" `").dimension("ownerIds", List.of(1001L)).build();
        DataScope customerOwner = DataScope.builder()
                .resourceDomain("customer").dimension("ownerIds", List.of(1001L)).build();
        DataScope docOwner = DataScope.builder()
                .resourceDomain("doc").dimension("ownerIds", List.of(1001L)).build();

        // 1. 单资源域（单表）+ 未声明域旧 Resolver -> 合法兼容
        DataPermissionHandler singleTableHandler = new DataPermissionHandler(List.of("biz_customers"));
        singleTableHandler.addRule(domainRule("biz_customers", "customer"));
        assertEquals("owner_id IN (1001)",
                singleTableHandler.buildExpression("biz_customers", undeclaredOwner, SqlCommandType.SELECT, "m").toString());

        // 2. 两张受治理表明确同属 customer 单资源域 -> 仍按单域兼容
        DataPermissionHandler multiTableSameDomain = new DataPermissionHandler(List.of("biz_customers", "biz_customer_contacts"));
        multiTableSameDomain.addRule(domainRule("biz_customers", "customer"));
        multiTableSameDomain.addRule(domainRule("biz_customer_contacts", "customer"));
        assertEquals("owner_id IN (1001)",
                multiTableSameDomain.buildExpression("biz_customers", undeclaredOwner, SqlCommandType.SELECT, "m").toString());
        assertEquals("owner_id IN (1001)",
                multiTableSameDomain.buildExpression("biz_customer_contacts", undeclaredOwner, SqlCommandType.SELECT, "m").toString());

        // 3-7. 多资源域体系（customer + doc），均使用同名 ownerIds
        DataPermissionHandler multiDomain = new DataPermissionHandler(List.of("biz_customers", "biz_docs"));
        multiDomain.addRule(domainRule("biz_customers", "customer"));
        multiDomain.addRule(domainRule("biz_docs", "doc"));

        // 未声明域、空白域、引号空域、未声明 ALL、空范围 -> 全部 fail-closed 拒绝（1 = 0）
        assertEquals("1 = 0", multiDomain.buildExpression("biz_customers", undeclaredOwner, SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0", multiDomain.buildExpression("biz_docs", undeclaredOwner, SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0", multiDomain.buildExpression("biz_customers", undeclaredAll, SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0", multiDomain.buildExpression("biz_docs", undeclaredAll, SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0", multiDomain.buildExpression("biz_customers", blankDomainOwner, SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0", multiDomain.buildExpression("biz_customers", quotedEmptyDomain, SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0", multiDomain.buildExpression("biz_customers", DataScope.empty(), SqlCommandType.SELECT, "m").toString());

        // 4 & 5 & 8. 明确声明 customer 仅命中 customer，明确声明 doc 仅命中 doc，未映射跨域拒绝
        assertEquals("owner_id IN (1001)",
                multiDomain.buildExpression("biz_customers", customerOwner, SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0",
                multiDomain.buildExpression("biz_docs", customerOwner, SqlCommandType.SELECT, "m").toString());
        assertEquals("owner_id IN (1001)",
                multiDomain.buildExpression("biz_docs", docOwner, SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0",
                multiDomain.buildExpression("biz_customers", docOwner, SqlCommandType.SELECT, "m").toString());

        // 9. 明确跨域 + 合法业务映射 -> 保留映射约束
        DataPermissionHandler mappedMultiDomain = new DataPermissionHandler(List.of("biz_customers", "biz_docs"));
        mappedMultiDomain.addRule(domainRule("biz_customers", "customer"));
        mappedMultiDomain.addRule(new DataPermissionRule() {
            @Override public String table() { return "biz_docs"; }
            @Override public String resourceDomain() { return "doc"; }
            @Override public Predicate predicate(DataScope s) { return Predicate.in("owner_id", s.values("ownerIds")); }
            @Override public Predicate mapForeignDomainPredicate(DataScope foreignScope) {
                if ("customer".equals(foreignScope.resourceDomain())) {
                    return Predicate.in("customer_owner_id", foreignScope.values("ownerIds"));
                }
                return Predicate.deny();
            }
        });
        assertEquals("customer_owner_id IN (1001)",
                mappedMultiDomain.buildExpression("biz_docs", customerOwner, SqlCommandType.SELECT, "m").toString());
        // 即使存在合法跨域映射，未声明域仍直接拒绝，不得借道跨域映射
        assertEquals("1 = 0",
                mappedMultiDomain.buildExpression("biz_docs", undeclaredOwner, SqlCommandType.SELECT, "m").toString());

        // 10. 外层来源域不明确 + 内层来源域明确 -> 外层拒绝导致整体 fail-closed，内层不得掩盖外层缺失依据
        assertEquals("1 = 0",
                multiDomain.buildExpression("biz_customers", null,
                        List.of(undeclaredOwner, customerOwner), SqlCommandType.SELECT, "m").toString());
        assertEquals("1 = 0",
                multiDomain.buildExpression("biz_customers", null,
                        List.of(undeclaredAll, customerOwner), SqlCommandType.SELECT, "m").toString());

        // 动态追加第二域规则后实时转为多域判定（无过期单域缓存）
        singleTableHandler.addRule(domainRule("biz_docs", "doc"));
        assertEquals("1 = 0",
                singleTableHandler.buildExpression("biz_customers", undeclaredOwner, SqlCommandType.SELECT, "m").toString());
    }

    private DataPermissionRule domainRule(String table, String domain) {
        return new DataPermissionRule() {
            @Override public String table() { return table; }
            @Override public String resourceDomain() { return domain; }
            @Override public Predicate predicate(DataScope s) {
                if (s.has("all")) {
                    return Predicate.allowAll();
                }
                return Predicate.in("owner_id", s.values("ownerIds"));
            }
        };
    }
}
