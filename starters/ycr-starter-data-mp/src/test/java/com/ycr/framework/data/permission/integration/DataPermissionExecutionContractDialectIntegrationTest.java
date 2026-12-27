package com.ycr.framework.data.permission.integration;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.DataPermissionInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.data.permission.annotation.DataPermissionIgnore;
import com.ycr.framework.data.permission.exception.DataPermissionException;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import com.ycr.framework.data.permission.scope.DataScopeResolver;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.mapping.SqlCommandType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P3.3 数据权限执行契约双数据库（MySQL 8.4 / PostgreSQL 16）真实集成测试（V1.1.1 A4 / A5 + B1 / B2 / B3 / E1）。
 *
 * <p>完整覆盖：ALL/SELF/DEPT、同操作角色 OR 并集、无关角色 ALL 排除、E1 原始 WHERE OR 正反向 6 类样本区分、
 * 跨调用帧交集、B1 同主体同操作 ALL → SELF 不复用旧缓存与越权写拒绝、B2 歧义帧精确绑定/无依据拒绝/跨资源域拒绝、
 * B3 非受治理表零解析短路与租户隔离保持、SELECT/UPDATE/DELETE 与拒绝前后数据库快照一致性。</p>
 */
@EnabledIfEnvironmentVariable(named = "YCR_DIALECT_INTEGRATION_TESTS", matches = "true")
@Testcontainers
@SpringBootTest(classes = DataPermissionExecutionContractDialectIntegrationTest.TestApplication.class)
@TestPropertySource(properties = {
        "ycr.tenant.enabled=true",
        "ycr.tenant.ignore-tables[0]=biz_customer_tags",
        "ycr.data.permission.enabled=true",
        "ycr.data.permission.governed-tables[0]=biz_customers",
        "ycr.data.permission.governed-tables[1]=biz_select_only_docs"
})
class DataPermissionExecutionContractDialectIntegrationTest {

    @Container
    private static final JdbcDatabaseContainer<?> DATABASE = SqlDialectContainer.create();

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CustomerMapper customerMapper;

    @Autowired
    private SelectOnlyDocMapper selectOnlyDocMapper;

    @Autowired
    private PublicNoticeMapper publicNoticeMapper;

    @Autowired
    private NestedCustomerService nestedService;

    @Autowired
    private DynamicScopeController dynamicScopeController;

    @Autowired
    private MybatisPlusInterceptor interceptor;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
        registry.add("spring.datasource.username", DATABASE::getUsername);
        registry.add("spring.datasource.password", DATABASE::getPassword);
        registry.add("spring.datasource.driver-class-name", DATABASE::getDriverClassName);
    }

    @BeforeEach
    void prepareDatabaseAndContext() {
        SqlDialectContainer.logDatabaseMetadata(jdbcTemplate.getDataSource(), getClass());
        dynamicScopeController.reset();

        jdbcTemplate.execute("drop table if exists biz_customer_tags");
        jdbcTemplate.execute("drop table if exists biz_customers");
        jdbcTemplate.execute("drop table if exists biz_select_only_docs");
        jdbcTemplate.execute("drop table if exists biz_public_notices");

        jdbcTemplate.execute("""
                create table biz_customers (
                    id bigint primary key,
                    tenant_id bigint not null,
                    owner_id bigint not null,
                    dept_id bigint not null,
                    status varchar(32) not null,
                    note varchar(64) not null
                )
                """);
        jdbcTemplate.execute("""
                create table biz_customer_tags (
                    id bigint primary key,
                    customer_id bigint not null,
                    dept_id bigint not null,
                    tag varchar(32) not null
                )
                """);
        jdbcTemplate.execute("""
                create table biz_select_only_docs (
                    id bigint primary key,
                    tenant_id bigint not null,
                    owner_id bigint not null,
                    title varchar(64) not null
                )
                """);
        jdbcTemplate.execute("""
                create table biz_public_notices (
                    id bigint primary key,
                    tenant_id bigint not null,
                    title varchar(64) not null
                )
                """);

        // Tenant 42 区分数据集（用户 1001 归属 dept 10）：
        // 1: SELF + DEPT (OPEN, tag=key)       -> E1 正向 OPEN+key
        // 2: SELF + OTHER_DEPT (OPEN, tag=key) -> 区分 SELF 与 DEPT；E1 正向 OPEN+key
        // 3: OTHER + DEPT (OPEN, tag=key)      -> 区分 DEPT 与 SELF；E1 正向 OPEN+key
        // 4: OTHER + OTHER_DEPT (OPEN, tag=key)-> E1 反向：范围外但 status/tag/tenant 满足
        // 5: SELF + DEPT (VIP, tag=key)        -> E1 正向：VIP+key（证明 OR 中 VIP 分支生效）
        // 7: SELF + DEPT (CLOSED, tag=key)     -> E1 反向：CLOSED+key（证明原 WHERE 状态过滤未被丢弃）
        // 8: SELF + DEPT (OPEN, tag=other)     -> E1 反向：OPEN+非key（证明 AND/OR 优先级分组正确）
        // Tenant 99 跨租户对照：
        // 6: 同 owner 1001 + 同 dept 10 (OPEN, tag=key) -> E1 反向：跨租户 OPEN
        // 9: 同 owner 1001 + 同 dept 10 (VIP, tag=key)  -> E1 反向：跨租户 VIP（证明 OR 不绕过租户）
        jdbcTemplate.update("insert into biz_customers values (1, 42, 1001, 10, 'OPEN', 'init-1')");
        jdbcTemplate.update("insert into biz_customers values (2, 42, 1001, 20, 'OPEN', 'init-2')");
        jdbcTemplate.update("insert into biz_customers values (3, 42, 2002, 10, 'OPEN', 'init-3')");
        jdbcTemplate.update("insert into biz_customers values (4, 42, 2002, 20, 'OPEN', 'init-4')");
        jdbcTemplate.update("insert into biz_customers values (5, 42, 1001, 10, 'VIP', 'init-5')");
        jdbcTemplate.update("insert into biz_customers values (6, 99, 1001, 10, 'OPEN', 'init-6')");
        jdbcTemplate.update("insert into biz_customers values (7, 42, 1001, 10, 'CLOSED', 'init-7')");
        jdbcTemplate.update("insert into biz_customers values (8, 42, 1001, 10, 'OPEN', 'init-8')");
        jdbcTemplate.update("insert into biz_customers values (9, 99, 1001, 10, 'VIP', 'init-9')");

        jdbcTemplate.update("insert into biz_customer_tags values (11, 1, 999, 'key')");
        jdbcTemplate.update("insert into biz_customer_tags values (12, 2, 999, 'key')");
        jdbcTemplate.update("insert into biz_customer_tags values (13, 3, 999, 'key')");
        jdbcTemplate.update("insert into biz_customer_tags values (14, 4, 999, 'key')");
        jdbcTemplate.update("insert into biz_customer_tags values (15, 5, 999, 'key')");
        jdbcTemplate.update("insert into biz_customer_tags values (16, 6, 999, 'key')");
        jdbcTemplate.update("insert into biz_customer_tags values (17, 7, 999, 'key')");
        jdbcTemplate.update("insert into biz_customer_tags values (18, 8, 999, 'other')");
        jdbcTemplate.update("insert into biz_customer_tags values (19, 9, 999, 'key')");

        jdbcTemplate.update("insert into biz_select_only_docs values (101, 42, 1001, 'doc-101')");
        jdbcTemplate.update("insert into biz_select_only_docs values (102, 42, 2002, 'doc-102')");

        // 非受治理但受租户隔离的公共表（B3 实测）
        jdbcTemplate.update("insert into biz_public_notices values (201, 42, 'notice-42-a')");
        jdbcTemplate.update("insert into biz_public_notices values (202, 42, 'notice-42-b')");
        jdbcTemplate.update("insert into biz_public_notices values (203, 99, 'notice-99')");

        setIdentity(42L, 1001L, 10L, Set.of());
    }

    @AfterEach
    void tearDown() {
        dynamicScopeController.reset();
        DataScopeContext.clear();
        AuthorizedOperationContextHolder.clear();
        UserContextHolder.clear();
        TenantContextHolder.clear();
    }

    @Test
    @DisplayName("A5 + E1：ALL/SELF/DEPT、同操作角色并集、原WHERE OR 6类正反向样本区分与分页COUNT一致")
    void sameOperationUnionAndWhereOrDiscriminationShouldRespectTenantAndPagination() {
        assertThat(interceptor.getInterceptors())
                .extracting(Object::getClass)
                .containsExactly(
                        TenantLineInnerInterceptor.class,
                        DataPermissionInterceptor.class,
                        PaginationInnerInterceptor.class);

        // 1. ALL（ALLOW_ALL）：可读当前租户 42 全部 7 条，绝不可读租户 99 的 6、9
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_READ_ALL"));
        assertThat(runWithOp("customer:read", () -> customerMapper.findAllIds()))
                .containsExactly(1L, 2L, 3L, 4L, 5L, 7L, 8L);

        // 2. SELF：1, 2, 5, 7, 8（含本人在其他部门的 2）
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_READ_SELF"));
        assertThat(runWithOp("customer:read", () -> customerMapper.findAllIds()))
                .containsExactly(1L, 2L, 5L, 7L, 8L);

        // 3. DEPT：1, 3, 5, 7, 8（含他人在本部门的 3）
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_READ_DEPT"));
        assertThat(runWithOp("customer:read", () -> customerMapper.findAllIds()))
                .containsExactly(1L, 3L, 5L, 7L, 8L);

        // 4. 同操作角色并集 + 无关角色 ALL 不参与：SELF OR DEPT -> (1, 2, 3, 5, 7, 8)，绝不含 4
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_READ_SELF", "ROLE_READ_DEPT", "ROLE_DELETE_ALL"));
        assertThat(runWithOp("customer:read", () -> customerMapper.findAllIds()))
                .containsExactly(1L, 2L, 3L, 5L, 7L, 8L);

        // 5. E1 正反向 6 类样本完整区分（JOIN 非受治理表 biz_customer_tags 且同含 dept_id 列）：
        //    WHERE (c.status = 'OPEN' OR c.status = 'VIP') AND t.tag = 'key'
        //    - 返回：1(OPEN+key), 2(OPEN+key), 3(OPEN+key), 5(VIP+key)
        //    - 排除：7(CLOSED+key), 8(OPEN+other), 4(范围外), 6/9(租户99)
        assertThat(runWithOp("customer:read", () -> customerMapper.findIdsWithStatusOrAndJoinTag("key")))
                .containsExactly(1L, 2L, 3L, 5L);

        // 6. 分页明细与 COUNT 严格一致（SELF OR DEPT 共 6 条，每页 2 条 -> total=6, records=[1,2]）
        IPage<Long> page = runWithOp("customer:read", () -> customerMapper.findVisiblePage(Page.of(1, 2)));
        assertThat(page.getTotal()).isEqualTo(6);
        assertThat(page.getRecords()).containsExactly(1L, 2L);
    }

    @Test
    @DisplayName("A5：跨调用帧嵌套交集（SELF+ALL/ALL+SELF/SELF+DEPT/DEPT+SELF/空交集）、先读后改、异常恢复与内层Ignore保护")
    void nestedCallFramesShouldIntersectRestoreOnExitAndBlockInnerIgnore() {
        // 1. 外层 SELF + 内层 ALL -> 保持 SELF
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_EXPORT_SELF", "ROLE_READ_ALL"));
        assertThat(runWithOp("customer:export", () -> runWithOp("customer:read", () -> customerMapper.findAllIds())))
                .containsExactly(1L, 2L, 5L, 7L, 8L);

        // 2. 外层 ALL + 内层 SELF -> 收窄为 SELF
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_EXPORT_ALL", "ROLE_READ_SELF"));
        assertThat(runWithOp("customer:export", () -> runWithOp("customer:read", () -> customerMapper.findAllIds())))
                .containsExactly(1L, 2L, 5L, 7L, 8L);

        // 3. 外层 SELF + 内层 DEPT -> 真实交集 SELF AND DEPT (1, 5, 7, 8)，排除仅 SELF 的 2 和仅 DEPT 的 3
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_EXPORT_SELF", "ROLE_READ_DEPT"));
        assertThat(runWithOp("customer:export", () -> runWithOp("customer:read", () -> customerMapper.findAllIds())))
                .containsExactly(1L, 5L, 7L, 8L);

        // 4. 外层 DEPT + 内层 SELF -> 同样为真实交集 DEPT AND SELF (1, 5, 7, 8)
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_EXPORT_DEPT", "ROLE_READ_SELF"));
        assertThat(runWithOp("customer:export", () -> runWithOp("customer:read", () -> customerMapper.findAllIds())))
                .containsExactly(1L, 5L, 7L, 8L);

        // 5. DEPT(10) 与 DEPT(20) 无交集 -> 空结果集
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_EXPORT_DEPT", "ROLE_DEPT_20"));
        assertThat(runWithOp("customer:export", () -> runWithOp("customer:dept20", () -> customerMapper.findAllIds())))
                .isEmpty();

        // 6. 无新权限辅助方法继承外层 SELF；内层 @DataPermissionIgnore 绝不得解除外层 SELF
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_EXPORT_SELF"));
        runWithOp("customer:export", () -> {
            assertThat(nestedService.helperWithoutNewPermission()).containsExactly(1L, 2L, 5L, 7L, 8L);
            assertThat(nestedService.innerIgnoredAttempt()).containsExactly(1L, 2L, 5L, 7L, 8L);
            return null;
        });

        // 7. 内层正常返回与异常退出后，外层范围完整恢复
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_EXPORT_ALL", "ROLE_READ_SELF"));
        runWithOp("customer:export", () -> {
            assertThat(runWithOp("customer:read", () -> customerMapper.findAllIds())).containsExactly(1L, 2L, 5L, 7L, 8L);
            assertThat(customerMapper.findAllIds()).containsExactly(1L, 2L, 3L, 4L, 5L, 7L, 8L);

            assertThatThrownBy(() -> runWithOp("customer:read", () -> {
                assertThat(customerMapper.findAllIds()).containsExactly(1L, 2L, 5L, 7L, 8L);
                throw new IllegalStateException("inner-failure");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(customerMapper.findAllIds()).containsExactly(1L, 2L, 3L, 4L, 5L, 7L, 8L);
            return null;
        });

        // 8. 同请求先读（ALL）后改（SELF）
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_READ_ALL", "ROLE_UPDATE_SELF"));
        assertThat(runWithOp("customer:read", () -> customerMapper.findAllIds()))
                .containsExactly(1L, 2L, 3L, 4L, 5L, 7L, 8L);
        assertThat(runWithOp("customer:update", () -> customerMapper.updateNoteById(3L, "hacked"))).isZero();
        assertThat(jdbcTemplate.queryForObject("select note from biz_customers where id = 3", String.class))
                .isEqualTo("init-3");
        assertThat(runWithOp("customer:update", () -> customerMapper.updateNoteById(1L, "updated-own"))).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select note from biz_customers where id = 1", String.class))
                .isEqualTo("updated-own");
    }

    @Test
    @DisplayName("A4：受治理表UPDATE/DELETE、无匹配命令/Mapper、全SKIP、空范围、歧义操作均拒绝且数据库零变化")
    void governedWriteAndFailClosedScenariosMustNotMutateDatabaseRows() {
        List<Map<String, Object>> customersBefore = snapshot("biz_customers");
        List<Map<String, Object>> docsBefore = snapshot("biz_select_only_docs");

        // 1. SELF DELETE 拒绝他人记录(3)与跨租户(6)
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_DELETE_SELF"));
        assertThat(runWithOp("customer:delete", () -> customerMapper.deleteById(3L))).isZero();
        assertThat(runWithOp("customer:delete", () -> customerMapper.deleteById(6L))).isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // 2. SELECT-only 受治理表拒绝 UPDATE / DELETE
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_DOC_READ_SELF"));
        assertThat(runWithOp("doc:read", () -> selectOnlyDocMapper.findIds())).containsExactly(101L);
        assertThat(runWithOp("doc:read", () -> selectOnlyDocMapper.updateTitle(101L, "mutated"))).isZero();
        assertThat(runWithOp("doc:read", () -> selectOnlyDocMapper.deleteDoc(101L))).isZero();
        assertThat(snapshot("biz_select_only_docs")).isEqualTo(docsBefore);

        // 3. 当前 Mapper 无匹配(appliesTo=false) -> 0 行
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_UPDATE_SELF"));
        assertThat(runWithOp("customer:update", () -> customerMapper.excludedMapperUpdate(1L, "bypassed"))).isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // 4. 全 SKIP -> 0 行
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_SKIP_ONLY"));
        assertThat(runWithOp("customer:skip", () -> customerMapper.updateNoteById(1L, "skipped"))).isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // 5. 空有效范围 -> 0 行
        setIdentity(42L, 1001L, 10L, Set.of());
        assertThat(runWithOp("customer:update", () -> customerMapper.updateNoteById(1L, "no-scope"))).isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // 6. 歧义授权操作（ambiguous=true）-> 抛出 DataPermissionException 中止，数据未变
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_UPDATE_ALL"));
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
        try {
            assertThatThrownBy(() -> customerMapper.updateNoteById(1L, "ambiguous-write"))
                    .hasRootCauseInstanceOf(DataPermissionException.class);
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // 7. 合法 SELF DELETE 删除本人记录(id=2) 生效
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_DELETE_SELF"));
        assertThat(runWithOp("customer:delete", () -> customerMapper.deleteById(2L))).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select count(*) from biz_customers where id = 2", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("B1 + B2 + B3 真实双库实证：同操作ALL->SELF收窄与拒写、歧义嵌套/无依据/跨资源域拒绝、非受治理表零解析短路")
    void b1B2B3RealDatabaseVerificationShouldEnforceFreshScopeExactBindingAndShortCircuit() {
        List<Map<String, Object>> customersBefore = snapshot("biz_customers");

        // --- B1 真实双库验证：同一用户/租户/部门/角色/权限/操作码，不调用 clear()，范围由 ALL 收窄为 SELF ---
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_DYNAMIC"));
        dynamicScopeController.overrideScope.set(DataScope.builder()
                .resourceDomain("customer").dimension("all", List.of(true)).build());
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.findAllIds()))
                .containsExactly(1L, 2L, 3L, 4L, 5L, 7L, 8L);

        // 不修改任何身份/角色/权限/操作码、不调用 DataScopeContext.clear()，仅收窄有效范围为 SELF
        dynamicScopeController.overrideScope.set(DataScope.builder()
                .resourceDomain("customer").dimension("ownerIds", List.of(1001L)).build());
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.findAllIds()))
                .containsExactly(1L, 2L, 5L, 7L, 8L);
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.updateNoteById(3L, "b1-unauthorized-write")))
                .isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);
        dynamicScopeController.overrideScope.set(null);

        // --- B2 真实双库验证 ---
        // B2-1: 外层显式 ALL + 内层歧义无依据 -> 必须拒绝（不得被外层 ALL 掩盖），且越权写入不改变数据
        DataScope explicitAll = DataScope.builder().resourceDomain("customer").dimension("all", List.of(true)).build();
        DataScopeContext.runWithScope(explicitAll, () -> {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
            try {
                assertThatThrownBy(() -> customerMapper.findAllIds())
                        .hasRootCauseInstanceOf(DataPermissionException.class);
                assertThatThrownBy(() -> customerMapper.updateNoteById(3L, "b2-ambiguous-write"))
                        .hasRootCauseInstanceOf(DataPermissionException.class);
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
            return null;
        });
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // B2-2: 无任何授权依据（空栈 + 无显式范围）访问受治理表 -> 拒绝且不改写数据
        assertThatThrownBy(() -> customerMapper.findAllIds())
                .hasRootCauseInstanceOf(DataPermissionException.class);
        assertThatThrownBy(() -> customerMapper.updateNoteById(1L, "no-basis-write"))
                .hasRootCauseInstanceOf(DataPermissionException.class);
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // B2-3: 不同资源域（order 域携带同名维度 ownerIds=[1001]）缺失跨资源域映射 -> 拒绝（0 行 / 写拒绝）
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_FOREIGN_ORDER_DOMAIN", "ROLE_READ_SELF"));
        assertThat(runWithOp("order:export", () -> runWithOp("customer:read", () -> customerMapper.findAllIds())))
                .isEmpty();
        assertThat(runWithOp("order:export", () -> runWithOp("customer:read",
                () -> customerMapper.updateNoteById(1L, "foreign-domain-write")))).isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // B2-4: 歧义帧内普通手工 runWithScope(DEPT) 不得替代可信授权 -> 拒绝；
        // 仅经 runWithOperationBasis + 可信 resolveAmbiguous 授权后方可执行，并与外层唯一帧 SELF 交集得 [1, 5, 7, 8]
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_EXPORT_SELF"));
        DataScope innerDept = DataScope.builder().resourceDomain("customer").dimension("deptIds", List.of(10L)).build();
        runWithOp("customer:export", () -> {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:dept")));
            try {
                assertThatThrownBy(() -> DataScopeContext.runWithScope(innerDept, () -> customerMapper.findAllIds()))
                        .hasRootCauseInstanceOf(DataPermissionException.class);
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
            return null;
        });
        List<Long> trustedAmbiguousResult = runWithOp("customer:export", () -> {
            AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous(Set.of("customer:dept")));
            try {
                return DataScopeContext.runWithOperationBasis("customer:dept", () -> customerMapper.findAllIds());
            } finally {
                AuthorizedOperationContextHolder.pop();
            }
        });
        assertThat(trustedAmbiguousResult).containsExactly(1L, 5L, 7L, 8L);

        // --- B3 真实双库验证：非受治理表零 Resolver 调用短路 + 租户隔离保持 ---
        dynamicScopeController.resolverCalls.set(0);
        dynamicScopeController.failResolver.set(true);
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.ofAmbiguous());
        try {
            // 即使操作歧义且 Resolver 抛异常，非受治理表 biz_public_notices 仍可正常按租户 42 读取（不含租户 99 的 203）
            assertThat(publicNoticeMapper.findNoticeIds()).containsExactly(201L, 202L);
            assertThat(dynamicScopeController.resolverCalls.get()).isZero();
            // 同条件下访问受治理表 biz_customers 仍被 DataPermissionException 中止并保留底层异常根因
            assertThatThrownBy(() -> customerMapper.findAllIds())
                    .satisfies(ex -> {
                        boolean hasDataPermissionEx = false;
                        for (Throwable c = ex; c != null; c = c.getCause()) {
                            if (c instanceof DataPermissionException) {
                                hasDataPermissionEx = true;
                                break;
                            }
                        }
                        assertThat(hasDataPermissionEx).isTrue();
                    })
                    .hasRootCauseInstanceOf(IllegalStateException.class);
        } finally {
            AuthorizedOperationContextHolder.pop();
            dynamicScopeController.failResolver.set(false);
        }
    }

    @Test
    @DisplayName("B2-1 真实双库实证：多资源域体系下未声明域与未声明ALL双表均fail_closed，同域命中、未映射跨域拒绝、合法跨域映射生效")
    void b21MultiDomainUndeclaredScopeAndCrossDomainMappingShouldHoldOnRealDatabase() {
        List<Map<String, Object>> customersBefore = snapshot("biz_customers");
        List<Map<String, Object>> docsBefore = snapshot("biz_select_only_docs");
        setIdentity(42L, 1001L, 10L, Set.of("ROLE_DYNAMIC", "ROLE_READ_SELF", "ROLE_DOC_READ_SELF", "ROLE_PARTNER_READ"));

        // 1. 多资源域体系（customer + biz_select_only_docs）下未声明域的 ownerIds=[1001] -> 客户表与文档表均返回空且越权写 0 行
        dynamicScopeController.overrideScope.set(DataScope.builder().dimension("ownerIds", List.of(1001L)).build());
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.findAllIds())).isEmpty();
        assertThat(runWithOp("customer:dynamic", () -> selectOnlyDocMapper.findIds())).isEmpty();
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.updateNoteById(1L, "undeclared-update"))).isZero();
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.deleteById(1L))).isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // 2. 多资源域体系下未声明域的 ALL -> 客户表与文档表均返回空且无法更新
        dynamicScopeController.overrideScope.set(DataScope.builder().dimension("all", List.of(true)).build());
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.findAllIds())).isEmpty();
        assertThat(runWithOp("customer:dynamic", () -> selectOnlyDocMapper.findIds())).isEmpty();
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.updateNoteById(1L, "undeclared-all-update"))).isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);

        // 3. 空白 resourceDomain 规范化后为空 -> 同样不得通配
        dynamicScopeController.overrideScope.set(DataScope.builder()
                .resourceDomain("   ").dimension("ownerIds", List.of(1001L)).build());
        assertThat(runWithOp("customer:dynamic", () -> customerMapper.findAllIds())).isEmpty();
        assertThat(runWithOp("customer:dynamic", () -> selectOnlyDocMapper.findIds())).isEmpty();

        // 4. 外层未声明域 + 内层明确 customer 域 -> 内层不得掩盖外层缺失域，整体返回空
        dynamicScopeController.overrideScope.set(DataScope.builder().dimension("all", List.of(true)).build());
        assertThat(runWithOp("customer:dynamic", () -> runWithOp("customer:read", () -> customerMapper.findAllIds())))
                .isEmpty();
        dynamicScopeController.overrideScope.set(null);

        // 5. 明确声明正确域：customer 仅命中共 5 行客户（文档为空）；doc 仅命中文档 101（客户为空）
        assertThat(runWithOp("customer:read", () -> customerMapper.findAllIds())).containsExactly(1L, 2L, 5L, 7L, 8L);
        assertThat(runWithOp("customer:read", () -> selectOnlyDocMapper.findIds())).isEmpty();
        assertThat(runWithOp("doc:read", () -> selectOnlyDocMapper.findIds())).containsExactly(101L);
        assertThat(runWithOp("doc:read", () -> customerMapper.findAllIds())).isEmpty();

        // 6. 明确声明合法跨域映射（partner_account -> customer）保留 owner_id IN (1001) 约束（不含他人记录 3, 4）
        assertThat(runWithOp("partner:read", () -> customerMapper.findAllIds())).containsExactly(1L, 2L, 5L, 7L, 8L);
        assertThat(runWithOp("partner:read", () -> customerMapper.updateNoteById(3L, "mapped-other-owner"))).isZero();
        assertThat(snapshot("biz_customers")).isEqualTo(customersBefore);
        assertThat(snapshot("biz_select_only_docs")).isEqualTo(docsBefore);
    }

    private List<Map<String, Object>> snapshot(String table) {
        return jdbcTemplate.queryForList("select * from " + table + " order by id");
    }

    private <T> T runWithOp(String permissionCode, java.util.function.Supplier<T> supplier) {
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique(permissionCode));
        try {
            return supplier.get();
        } finally {
            AuthorizedOperationContextHolder.pop();
        }
    }

    private void setIdentity(Long tenantId, Long userId, Long deptId, Set<String> roles) {
        TenantContext tenant = new TenantContext();
        tenant.setTenantId(tenantId);
        TenantContextHolder.set(tenant);

        UserContext user = new UserContext();
        user.setUserId(userId);
        user.setDeptId(deptId);
        user.setTenantId(tenantId);
        user.setRoles(roles);
        UserContextHolder.set(user);
    }

    static class DynamicScopeController {
        final AtomicReference<DataScope> overrideScope = new AtomicReference<>();
        final AtomicBoolean failResolver = new AtomicBoolean(false);
        final AtomicInteger resolverCalls = new AtomicInteger(0);

        void reset() {
            overrideScope.set(null);
            failResolver.set(false);
            resolverCalls.set(0);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @MapperScan(basePackageClasses = CustomerMapper.class)
    @Import(ContractConfiguration.class)
    static class TestApplication {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ContractConfiguration {

        @Bean
        DynamicScopeController dynamicScopeController() {
            return new DynamicScopeController();
        }

        @Bean
        NestedCustomerService nestedCustomerService(CustomerMapper mapper) {
            return new NestedCustomerService(mapper);
        }

        @Bean
        DataScopeResolver operationAwareDataScopeResolver(DynamicScopeController controller) {
            return new DataScopeResolver() {
                @Override
                public DataScope resolve() {
                    controller.resolverCalls.incrementAndGet();
                    if (controller.failResolver.get()) {
                        throw new IllegalStateException("simulated resolver outage");
                    }
                    return DataScope.empty();
                }

                @Override
                public DataScope resolve(AuthorizedOperationContext operation) {
                    controller.resolverCalls.incrementAndGet();
                    if (controller.failResolver.get()) {
                        throw new IllegalStateException("simulated resolver outage");
                    }
                    if (operation != null && "customer:dynamic".equals(operation.permissionCode())
                            && controller.overrideScope.get() != null) {
                        return controller.overrideScope.get();
                    }
                    UserContext user = UserContextHolder.get();
                    if (user == null || user.getRoles() == null || operation == null || !operation.isUnique()) {
                        return DataScope.empty();
                    }
                    String op = operation.permissionCode();
                    Set<String> roles = user.getRoles();
                    if ("order:export".equals(op) && roles.contains("ROLE_FOREIGN_ORDER_DOMAIN")) {
                        // 不同资源域（order），故意使用同名维度 ownerIds 检验跨资源域隔离
                        return DataScope.builder()
                                .resourceDomain("order")
                                .dimension("ownerIds", List.of(user.getUserId()))
                                .build();
                    }
                    if ("partner:read".equals(op) && roles.contains("ROLE_PARTNER_READ")) {
                        return DataScope.builder()
                                .resourceDomain("partner_account")
                                .dimension("ownerIds", List.of(user.getUserId()))
                                .build();
                    }
                    DataScope.Builder builder = DataScope.builder().resourceDomain("customer");
                    boolean allowAll = false;
                    List<Long> ownerIds = new ArrayList<>();
                    List<Long> deptIds = new ArrayList<>();
                    boolean skipOnly = false;

                    if ("customer:read".equals(op)) {
                        if (roles.contains("ROLE_READ_ALL")) {
                            allowAll = true;
                        }
                        if (roles.contains("ROLE_READ_SELF")) {
                            ownerIds.add(user.getUserId());
                        }
                        if (roles.contains("ROLE_READ_DEPT")) {
                            deptIds.add(user.getDeptId());
                        }
                    } else if ("customer:export".equals(op)) {
                        if (roles.contains("ROLE_EXPORT_ALL")) {
                            allowAll = true;
                        }
                        if (roles.contains("ROLE_EXPORT_SELF")) {
                            ownerIds.add(user.getUserId());
                        }
                        if (roles.contains("ROLE_EXPORT_DEPT")) {
                            deptIds.add(user.getDeptId());
                        }
                    } else if ("customer:update".equals(op)) {
                        if (roles.contains("ROLE_UPDATE_ALL")) {
                            allowAll = true;
                        }
                        if (roles.contains("ROLE_UPDATE_SELF")) {
                            ownerIds.add(user.getUserId());
                        }
                    } else if ("customer:delete".equals(op)) {
                        if (roles.contains("ROLE_DELETE_ALL")) {
                            allowAll = true;
                        }
                        if (roles.contains("ROLE_DELETE_SELF")) {
                            ownerIds.add(user.getUserId());
                        }
                    } else if ("customer:dept20".equals(op) && roles.contains("ROLE_DEPT_20")) {
                        deptIds.add(20L);
                    } else if ("customer:skip".equals(op) && roles.contains("ROLE_SKIP_ONLY")) {
                        skipOnly = true;
                    } else if ("doc:read".equals(op) && roles.contains("ROLE_DOC_READ_SELF")) {
                        return DataScope.builder()
                                .resourceDomain("biz_select_only_docs")
                                .dimension("ownerIds", List.of(user.getUserId()))
                                .build();
                    }

                    if (allowAll) {
                        builder.dimension("all", List.of(true));
                    }
                    if (!ownerIds.isEmpty()) {
                        builder.dimension("ownerIds", ownerIds);
                    }
                    if (!deptIds.isEmpty()) {
                        builder.dimension("deptIds", deptIds);
                    }
                    if (skipOnly) {
                        builder.dimension("skipOnly", List.of(true));
                    }
                    return builder.build();
                }

                @Override
                public DataScope resolveAmbiguous(AuthorizedOperationContext operation, String authorityKey) {
                    controller.resolverCalls.incrementAndGet();
                    if (controller.failResolver.get()) {
                        throw new IllegalStateException("simulated resolver outage");
                    }
                    UserContext user = UserContextHolder.get();
                    if (user != null && "customer:dept".equals(authorityKey)
                            && operation.hasGrantedPermission("customer:dept")) {
                        return DataScope.builder()
                                .resourceDomain("customer")
                                .dimension("deptIds", List.of(user.getDeptId()))
                                .build();
                    }
                    return null;
                }
            };
        }

        @Bean
        DataPermissionRule customerRule() {
            return new DataPermissionRule() {
                @Override
                public String table() {
                    return "biz_customers";
                }

                @Override
                public String resourceDomain() {
                    return "customer";
                }

                @Override
                public Predicate mapForeignDomainPredicate(DataScope foreignScope) {
                    if ("partner_account".equals(foreignScope.resourceDomain())) {
                        Collection<?> owners = foreignScope.values("ownerIds");
                        return owners.isEmpty() ? Predicate.deny() : Predicate.in("owner_id", owners);
                    }
                    return Predicate.deny();
                }

                @Override
                public boolean appliesTo(String mappedStatementId) {
                    return mappedStatementId == null || !mappedStatementId.endsWith(".excludedMapperUpdate");
                }

                @Override
                public Predicate predicate(DataScope scope) {
                    if (scope.has("skipOnly")) {
                        return Predicate.skip();
                    }
                    List<Predicate> roleBranches = new ArrayList<>();
                    if (scope.has("all")) {
                        roleBranches.add(Predicate.allowAll());
                    }
                    Collection<?> owners = scope.values("ownerIds");
                    if (!owners.isEmpty()) {
                        roleBranches.add(Predicate.in("owner_id", owners));
                    }
                    Collection<?> depts = scope.values("deptIds");
                    if (!depts.isEmpty()) {
                        roleBranches.add(Predicate.in("dept_id", depts));
                    }
                    return roleBranches.isEmpty() ? Predicate.deny() : Predicate.or(roleBranches);
                }
            };
        }

        @Bean
        DataPermissionRule selectOnlyDocRule() {
            return new DataPermissionRule() {
                @Override
                public String table() {
                    return "biz_select_only_docs";
                }

                @Override
                public Set<SqlCommandType> commands() {
                    return EnumSet.of(SqlCommandType.SELECT);
                }

                @Override
                public Predicate predicate(DataScope scope) {
                    Collection<?> owners = scope.values("ownerIds");
                    return owners.isEmpty() ? Predicate.deny() : Predicate.in("owner_id", owners);
                }
            };
        }
    }

    static class NestedCustomerService {

        private final CustomerMapper mapper;

        NestedCustomerService(CustomerMapper mapper) {
            this.mapper = mapper;
        }

        public List<Long> helperWithoutNewPermission() {
            return mapper.findAllIds();
        }

        @DataPermissionIgnore
        public List<Long> innerIgnoredAttempt() {
            return mapper.findAllIds();
        }
    }

    @Mapper
    interface CustomerMapper {

        @Select("select c.id from biz_customers c order by c.id")
        List<Long> findAllIds();

        @Select("""
                select c.id
                from biz_customers c
                join biz_customer_tags t on t.customer_id = c.id
                where (c.status = 'OPEN' or c.status = 'VIP')
                  and t.tag = #{tag}
                order by c.id
                """)
        List<Long> findIdsWithStatusOrAndJoinTag(@Param("tag") String tag);

        @Select("select c.id from biz_customers c order by c.id")
        IPage<Long> findVisiblePage(IPage<Long> page);

        @Update("update biz_customers set note = #{note} where id = #{id}")
        int updateNoteById(@Param("id") Long id, @Param("note") String note);

        @Update("update biz_customers set note = #{note} where id = #{id}")
        int excludedMapperUpdate(@Param("id") Long id, @Param("note") String note);

        @Delete("delete from biz_customers where id = #{id}")
        int deleteById(@Param("id") Long id);
    }

    @Mapper
    interface SelectOnlyDocMapper {

        @Select("select id from biz_select_only_docs order by id")
        List<Long> findIds();

        @Update("update biz_select_only_docs set title = #{title} where id = #{id}")
        int updateTitle(@Param("id") Long id, @Param("title") String title);

        @Delete("delete from biz_select_only_docs where id = #{id}")
        int deleteDoc(@Param("id") Long id);
    }

    @Mapper
    interface PublicNoticeMapper {

        @Select("select id from biz_public_notices order by id")
        List<Long> findNoticeIds();
    }
}
