package com.ycr.framework.data.permission.integration;

import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.data.permission.annotation.DataPermissionIgnore;
import com.ycr.framework.data.permission.aspect.DataPermissionAspect;
import com.ycr.framework.data.permission.exception.DataPermissionException;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import com.ycr.framework.data.permission.scope.DataScopeResolver;
import com.ycr.framework.data.permission.scope.DataScopeThreadContextAccessor;
import com.ycr.framework.security.annotation.RequireAnyPermission;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.aspect.AuthorizeAspect;
import com.ycr.framework.security.exception.ForbiddenException;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * E2：真实 Spring AOP 授权切面（AuthorizeAspect + DataPermissionAspect）→ 跨代理 Bean 调用 →
 * MyBatis-Plus 最终拦截器链 → 真实 MySQL 8.4 / PostgreSQL 16 数据库端到端闭环验证。
 *
 * <p>本测试零手动 {@code AuthorizedOperationContextHolder.push(...)}，全部授权操作帧由真实
 * {@link RequirePermission} / {@link RequireAnyPermission} 经由真实 Spring 代理触发与弹出。</p>
 */
@EnabledIfEnvironmentVariable(named = "YCR_DIALECT_INTEGRATION_TESTS", matches = "true")
@Testcontainers
@SpringBootTest(classes = SecurityAopDataPermissionDialectIntegrationTest.TestApplication.class)
@TestPropertySource(properties = {
        "ycr.security.enabled=true",
        "ycr.tenant.enabled=true",
        "ycr.data.permission.enabled=true",
        "ycr.data.permission.governed-tables[0]=aop_customers"
})
class SecurityAopDataPermissionDialectIntegrationTest {

    @Container
    private static final JdbcDatabaseContainer<?> DATABASE = SqlDialectContainer.create();

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CustomerExportFacade exportFacade;

    @Autowired
    private CustomerReadService readService;

    @Autowired
    private CustomerWriteService writeService;

    @Autowired
    private AmbiguousCustomerService ambiguousService;

    @Autowired
    private ScopeSwitchHolder scopeSwitchHolder;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
        registry.add("spring.datasource.username", DATABASE::getUsername);
        registry.add("spring.datasource.password", DATABASE::getPassword);
        registry.add("spring.datasource.driver-class-name", DATABASE::getDriverClassName);
    }

    @BeforeEach
    void setUp() {
        SqlDialectContainer.logDatabaseMetadata(jdbcTemplate.getDataSource(), getClass());
        scopeSwitchHolder.reset();

        jdbcTemplate.execute("drop table if exists aop_customers");
        jdbcTemplate.execute("""
                create table aop_customers (
                    id bigint primary key,
                    tenant_id bigint not null,
                    owner_id bigint not null,
                    dept_id bigint not null,
                    note varchar(64) not null
                )
                """);
        // 标准区分数据集：
        // 1: SELF + DEPT
        // 2: SELF + OTHER_DEPT
        // 3: OTHER + DEPT
        // 4: OTHER + OTHER_DEPT
        // 5: SELF + DEPT
        // 6: OTHER TENANT (99)
        jdbcTemplate.update("insert into aop_customers values (1, 42, 1001, 10, 'init-1')");
        jdbcTemplate.update("insert into aop_customers values (2, 42, 1001, 20, 'init-2')");
        jdbcTemplate.update("insert into aop_customers values (3, 42, 2002, 10, 'init-3')");
        jdbcTemplate.update("insert into aop_customers values (4, 42, 2002, 20, 'init-4')");
        jdbcTemplate.update("insert into aop_customers values (5, 42, 1001, 10, 'init-5')");
        jdbcTemplate.update("insert into aop_customers values (6, 99, 1001, 10, 'init-6')");

        setUser(42L, 1001L, 10L, Set.of("customer:export", "customer:read", "customer:update"));
    }

    @AfterEach
    void tearDown() {
        scopeSwitchHolder.reset();
        UserContextHolder.clear();
        TenantContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
        DataScopeContext.clear();
    }

    @Test
    @DisplayName("E2：真实Spring代理跨Bean嵌套（外层SELF→内层DEPT交集→正常及异常恢复→退出零残留→二次独立调用不复用旧范围）")
    void realSpringAopCrossProxyShouldEnforceNestedIntersectionRestoreAndFreshScope() {
        // 证明全部 Bean 与生产切面均为真实 Spring 代理，非手工模拟
        assertThat(applicationContext.getBeansOfType(AuthorizeAspect.class)).hasSize(1);
        assertThat(applicationContext.getBeansOfType(DataPermissionAspect.class)).hasSize(1);
        assertThat(AopUtils.isAopProxy(exportFacade)).isTrue();
        assertThat(AopUtils.isAopProxy(readService)).isTrue();
        assertThat(AopUtils.isAopProxy(writeService)).isTrue();
        assertThat(AopUtils.isAopProxy(ambiguousService)).isTrue();

        // 1. 外层 SELF 单独读取 -> [1, 2, 5]
        assertThat(exportFacade.exportOnly()).containsExactly(1L, 2L, 5L);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
        assertThat(DataScopeContext.hasExplicitFrames()).isFalse();
        assertThat(new DataScopeThreadContextAccessor().capture()).isNull();

        // 2. 跨代理嵌套：外层 SELF -> 内层 DEPT -> 交集 [1, 5]，内层正常返回后外层恢复 [1, 2, 5]
        ExportTrace normalTrace = exportFacade.exportThenReadNested();
        assertThat(normalTrace.outerBefore()).containsExactly(1L, 2L, 5L);
        assertThat(normalTrace.innerNested()).containsExactly(1L, 5L);
        assertThat(normalTrace.innerIgnored()).containsExactly(1L, 2L, 5L);
        assertThat(normalTrace.outerAfter()).containsExactly(1L, 2L, 5L);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
        assertThat(DataScopeContext.hasExplicitFrames()).isFalse();
        assertThat(new DataScopeThreadContextAccessor().capture()).isNull();

        // 3. 跨代理异常恢复：内层 DEPT 抛业务异常后，外层捕获并再次查询仍恢复为 [1, 2, 5]
        ExportTrace failureRecoveryTrace = exportFacade.exportThenInnerThrows();
        assertThat(failureRecoveryTrace.outerBefore()).containsExactly(1L, 2L, 5L);
        assertThat(failureRecoveryTrace.innerNested()).containsExactly(1L, 5L);
        assertThat(failureRecoveryTrace.outerAfter()).containsExactly(1L, 2L, 5L);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
        assertThat(DataScopeContext.hasExplicitFrames()).isFalse();
        assertThat(new DataScopeThreadContextAccessor().capture()).isNull();

        // 4. 同主体、同权限码下一次独立真实代理调用：不调用 clear()，范围由 ALL 收窄为 SELF 时不得复用旧 ALL
        scopeSwitchHolder.exportScopeMode.set("ALL");
        assertThat(exportFacade.exportOnly()).containsExactly(1L, 2L, 3L, 4L, 5L);
        scopeSwitchHolder.exportScopeMode.set("SELF");
        assertThat(exportFacade.exportOnly()).containsExactly(1L, 2L, 5L);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
    }

    @Test
    @DisplayName("E2：无权限调用在进入业务前被AuthorizeAspect拒绝且不执行SQL，越权写与歧义权限均不修改数据库")
    void unauthorizedAndAmbiguousAopCallsMustNotExecuteSqlOrMutateDatabase() {
        List<Map<String, Object>> beforeRows = jdbcTemplate.queryForList("select * from aop_customers order by id");

        // 1. 无 customer:export 权限 -> 被 AuthorizeAspect 直接拦截，不进入业务方法，不执行 SQL
        setUser(42L, 1001L, 10L, Set.of("customer:read"));
        int invocationsBefore = scopeSwitchHolder.exportMethodExecutions.get();
        assertThatThrownBy(() -> exportFacade.exportOnly())
                .isInstanceOf(ForbiddenException.class);
        assertThat(scopeSwitchHolder.exportMethodExecutions.get()).isEqualTo(invocationsBefore);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();

        // 2. 真实 @RequireAnyPermission 歧义调用（无绑定显式范围）-> 拒绝且不修改数据库
        setUser(42L, 1001L, 10L, Set.of("customer:read", "customer:export", "customer:update"));
        assertThatThrownBy(() -> ambiguousService.updateWithoutExplicitScope(1L, "ambiguous-hijack"))
                .hasRootCauseInstanceOf(DataPermissionException.class);
        assertThat(jdbcTemplate.queryForList("select * from aop_customers order by id")).isEqualTo(beforeRows);

        // 3. 真实 @RequirePermission("customer:update") SELF 越权写他人记录(id=3)与跨租户(id=6) -> 0 行，数据未变
        assertThat(writeService.updateNote(3L, "hijack-other-owner")).isZero();
        assertThat(writeService.updateNote(6L, "hijack-other-tenant")).isZero();
        assertThat(jdbcTemplate.queryForList("select * from aop_customers order by id")).isEqualTo(beforeRows);

        // 4. 合法 SELF 写本人记录(id=1) -> 精确更新 1 行
        assertThat(writeService.updateNote(1L, "legit-self-update")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select note from aop_customers where id = 1", String.class))
                .isEqualTo("legit-self-update");
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
    }

    @Test
    @DisplayName("B2-2：真实@RequireAnyPermission代理下手工ALL不得越权扩大，未授权候选权限被拒，可信依据精确返回SELF并保留外层约束与任务隔离")
    void realRequireAnyPermissionMustBlockHandcraftedAllAndEnforceTrustedBasis() {
        List<Map<String, Object>> beforeRows = jdbcTemplate.queryForList("select * from aop_customers order by id");

        // 主体严格仅拥有 customer:read（对应 SELF=[1,2,5]），不拥有 customer:export（对应更宽范围 ALL）
        setUser(42L, 1001L, 10L, Set.of("customer:read"));
        scopeSwitchHolder.exportScopeMode.set("ALL");

        // 1. 真实 @RequireAnyPermission({"customer:read","customer:export"}) 内仅手工压入 ALL（无可信依据）-> 拒绝，数据未变
        assertThatThrownBy(() -> ambiguousService.readWithHandcraftedAllOnly())
                .hasRootCauseInstanceOf(DataPermissionException.class);
        assertThatThrownBy(() -> ambiguousService.updateWithHandcraftedAllOnly(3L, "any-raw-all-hijack"))
                .hasRootCauseInstanceOf(DataPermissionException.class);
        assertThat(jdbcTemplate.queryForList("select * from aop_customers order by id")).isEqualTo(beforeRows);

        // 2. 尝试引用未授权的候选权限码 customer:export 作为依据 -> 框架直接拒绝，数据未变
        assertThatThrownBy(() -> ambiguousService.readWithDeclaredBasis("customer:export"))
                .hasRootCauseInstanceOf(DataPermissionException.class);
        assertThat(jdbcTemplate.queryForList("select * from aop_customers order by id")).isEqualTo(beforeRows);

        // 3. 使用已授权的 customer:read 可信依据 + 手工叠加 ALL -> 仍严格为 SELF [1, 2, 5]（手工 ALL 不能放宽）
        assertThat(ambiguousService.readWithTrustedBasisAndHandcraftedAll("customer:read"))
                .containsExactly(1L, 2L, 5L);
        assertThat(ambiguousService.updateWithTrustedBasisAndHandcraftedAll("customer:read", 3L, "hijack-other"))
                .isZero();
        assertThat(jdbcTemplate.queryForList("select * from aop_customers order by id")).isEqualTo(beforeRows);

        // 4. 使用已授权的 customer:read 可信依据（SELF）+ 手工叠加 DEPT -> 按 AND 收窄为 [1, 5]
        assertThat(ambiguousService.readWithTrustedBasisAndHandcraftedDept("customer:read"))
                .containsExactly(1L, 5L);

        // 5. 外层唯一 SELF(@RequirePermission("customer:export")) -> 内层 @RequireAnyPermission 可信 ALL -> 外层 SELF 仍保持 [1, 2, 5]
        setUser(42L, 1001L, 10L, Set.of("customer:export", "customer:all"));
        scopeSwitchHolder.exportScopeMode.set("SELF");
        ExportTrace outerSelfInnerAnyAll = exportFacade.exportThenNestedTrustedAnyAll();
        assertThat(outerSelfInnerAnyAll.outerBefore()).containsExactly(1L, 2L, 5L);
        assertThat(outerSelfInnerAnyAll.innerNested()).containsExactly(1L, 2L, 5L);
        assertThat(outerSelfInnerAnyAll.outerAfter()).containsExactly(1L, 2L, 5L);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
        assertThat(DataScopeContext.hasExplicitFrames()).isFalse();

        // 6. 内层 @RequireAnyPermission 抛异常退出后外层仍恢复为 [1, 2, 5] 且无残留
        ExportTrace outerRecovery = exportFacade.exportThenNestedAnyThrows();
        assertThat(outerRecovery.outerBefore()).containsExactly(1L, 2L, 5L);
        assertThat(outerRecovery.outerAfter()).containsExactly(1L, 2L, 5L);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();

        // 7. 无授权任务入口手工压入 ALL -> 拒绝；合法任务入口经可信 resolveTaskScope -> 返回 DEPT [1, 3, 5]
        DataScope handcraftedAll = DataScope.builder()
                .resourceDomain("aop_customers").dimension("all", List.of(true)).build();
        assertThatThrownBy(() -> DataScopeContext.runWithScope(handcraftedAll, () -> ambiguousService.unprotectedTaskRead()))
                .hasRootCauseInstanceOf(DataPermissionException.class);
        assertThat(DataScopeContext.runWithTaskAuthority("nightly-aop-sync", () -> ambiguousService.unprotectedTaskRead()))
                .containsExactly(1L, 3L, 5L);

        // 8. 合法正向写对照（仅拥有 customer:read 时通过可信依据更新本人记录 id=1）-> 1 行成功，其他记录未变
        setUser(42L, 1001L, 10L, Set.of("customer:read"));
        assertThat(ambiguousService.updateWithTrustedBasisAndHandcraftedAll("customer:read", 1L, "legit-any-self"))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select note from aop_customers where id = 1", String.class))
                .isEqualTo("legit-any-self");
        assertThat(jdbcTemplate.queryForObject("select note from aop_customers where id = 3", String.class))
                .isEqualTo("init-3");
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
    }

    @Test
    @DisplayName("真实 Any 代理同帧 SELF 不得切换为 ALL，冲突后仍限本人")
    void sameFrameConflictingBasisMustNotWidenReadsOrWrites() {
        setUser(42L, 1001L, 10L, Set.of("customer:read", "customer:all"));
        assertThat(AopUtils.isAopProxy(ambiguousService)).isTrue();
        assertThat(ambiguousService.readAfterConflictingBasis()).containsExactly(1L, 2L, 5L);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
        assertThat(new DataScopeThreadContextAccessor().capture()).isNull();
    }

    @Test
    @DisplayName("真实 Any 代理同帧 UPDATE 依据冲突不得修改他人记录，异常退出后可独立授权")
    void sameFrameConflictingBasisMustNotUpdateOtherOwners() {
        setUser(42L, 1001L, 10L, Set.of("customer:update", "customer:all"));
        List<Map<String, Object>> before = jdbcTemplate.queryForList("select * from aop_customers order by id");
        assertThatThrownBy(() -> ambiguousService.updateWithConflictingBasis(3L))
                .isInstanceOf(DataPermissionException.class);
        assertThat(jdbcTemplate.queryForList("select * from aop_customers order by id")).isEqualTo(before);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
        assertThat(new DataScopeThreadContextAccessor().capture()).isNull();
        assertThat(ambiguousService.readWithTrustedAllBasis()).containsExactly(1L, 2L, 3L, 4L, 5L);
    }

    private void setUser(Long tenantId, Long userId, Long deptId, Set<String> permissions) {
        TenantContext tenant = new TenantContext();
        tenant.setTenantId(tenantId);
        TenantContextHolder.set(tenant);

        UserContext user = new UserContext();
        user.setUserId(userId);
        user.setUsername("aop-user");
        user.setTenantId(tenantId);
        user.setDeptId(deptId);
        user.setPermissions(permissions);
        UserContextHolder.set(user);
    }

    record ExportTrace(List<Long> outerBefore, List<Long> innerNested, List<Long> innerIgnored, List<Long> outerAfter) {
    }

    static class ScopeSwitchHolder {
        final AtomicReference<String> exportScopeMode = new AtomicReference<>("SELF");
        final AtomicInteger exportMethodExecutions = new AtomicInteger(0);

        void reset() {
            exportScopeMode.set("SELF");
            exportMethodExecutions.set(0);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @MapperScan(basePackageClasses = CustomerAopMapper.class)
    @Import(AopDialectConfig.class)
    static class TestApplication {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class AopDialectConfig {

        @Bean
        ScopeSwitchHolder scopeSwitchHolder() {
            return new ScopeSwitchHolder();
        }

        @Bean
        CustomerReadService customerReadService(CustomerAopMapper mapper) {
            return new CustomerReadService(mapper);
        }

        @Bean
        CustomerExportFacade customerExportFacade(CustomerAopMapper mapper,
                                                  CustomerReadService readService,
                                                  AmbiguousCustomerService ambiguousService,
                                                  ScopeSwitchHolder switchHolder) {
            return new CustomerExportFacade(mapper, readService, ambiguousService, switchHolder);
        }

        @Bean
        CustomerWriteService customerWriteService(CustomerAopMapper mapper) {
            return new CustomerWriteService(mapper);
        }

        @Bean
        AmbiguousCustomerService ambiguousCustomerService(CustomerAopMapper mapper) {
            return new AmbiguousCustomerService(mapper);
        }

        @Bean
        DataScopeResolver aopDataScopeResolver(ScopeSwitchHolder switchHolder) {
            return new DataScopeResolver() {
                @Override
                public DataScope resolve() {
                    return DataScope.empty();
                }

                @Override
                public DataScope resolve(AuthorizedOperationContext operation) {
                    UserContext user = UserContextHolder.get();
                    if (user == null || operation == null || !operation.isUnique()) {
                        return DataScope.empty();
                    }
                    String op = operation.permissionCode();
                    if ("customer:export".equals(op)) {
                        if ("ALL".equals(switchHolder.exportScopeMode.get())) {
                            return DataScope.builder()
                                    .resourceDomain("aop_customers")
                                    .dimension("all", List.of(true))
                                    .build();
                        }
                        return DataScope.builder()
                                .resourceDomain("aop_customers")
                                .dimension("ownerIds", List.of(user.getUserId()))
                                .build();
                    }
                    if ("customer:read".equals(op)) {
                        return DataScope.builder()
                                .resourceDomain("aop_customers")
                                .dimension("deptIds", List.of(user.getDeptId()))
                                .build();
                    }
                    if ("customer:update".equals(op)) {
                        return DataScope.builder()
                                .resourceDomain("aop_customers")
                                .dimension("ownerIds", List.of(user.getUserId()))
                                .build();
                    }
                    return DataScope.empty();
                }

                @Override
                public DataScope resolveAmbiguous(AuthorizedOperationContext operation, String authorityKey) {
                    UserContext user = UserContextHolder.get();
                    if (user == null || authorityKey == null || !operation.hasGrantedPermission(authorityKey)) {
                        return null;
                    }
                    if ("customer:read".equals(authorityKey) || "customer:update".equals(authorityKey)) {
                        return DataScope.builder()
                                .resourceDomain("aop_customers")
                                .dimension("ownerIds", List.of(user.getUserId()))
                                .build();
                    }
                    if ("customer:all".equals(authorityKey)) {
                        return DataScope.builder()
                                .resourceDomain("aop_customers")
                                .dimension("all", List.of(true))
                                .build();
                    }
                    return null;
                }

                @Override
                public DataScope resolveTaskScope(String taskAuthorityKey) {
                    UserContext user = UserContextHolder.get();
                    if (user != null && "nightly-aop-sync".equals(taskAuthorityKey)) {
                        return DataScope.builder()
                                .resourceDomain("aop_customers")
                                .dimension("deptIds", List.of(user.getDeptId()))
                                .build();
                    }
                    return null;
                }
            };
        }

        @Bean
        DataPermissionRule aopCustomerRule() {
            return new DataPermissionRule() {
                @Override
                public String table() {
                    return "aop_customers";
                }

                @Override
                public Predicate predicate(DataScope scope) {
                    List<Predicate> branches = new ArrayList<>();
                    if (scope.has("all")) {
                        branches.add(Predicate.allowAll());
                    }
                    Collection<?> owners = scope.values("ownerIds");
                    if (!owners.isEmpty()) {
                        branches.add(Predicate.in("owner_id", owners));
                    }
                    Collection<?> depts = scope.values("deptIds");
                    if (!depts.isEmpty()) {
                        branches.add(Predicate.in("dept_id", depts));
                    }
                    return branches.isEmpty() ? Predicate.deny() : Predicate.or(branches);
                }
            };
        }
    }

    static class CustomerExportFacade {

        private final CustomerAopMapper mapper;
        private final CustomerReadService readService;
        private final AmbiguousCustomerService ambiguousService;
        private final ScopeSwitchHolder switchHolder;

        CustomerExportFacade(CustomerAopMapper mapper,
                             CustomerReadService readService,
                             AmbiguousCustomerService ambiguousService,
                             ScopeSwitchHolder switchHolder) {
            this.mapper = mapper;
            this.readService = readService;
            this.ambiguousService = ambiguousService;
            this.switchHolder = switchHolder;
        }

        @RequirePermission("customer:export")
        public List<Long> exportOnly() {
            switchHolder.exportMethodExecutions.incrementAndGet();
            return mapper.findAllIds();
        }

        @RequirePermission("customer:export")
        public ExportTrace exportThenReadNested() {
            List<Long> before = mapper.findAllIds();
            List<Long> inner = readService.readByDept();
            List<Long> ignored = readService.tryBypassWithIgnore();
            List<Long> after = mapper.findAllIds();
            return new ExportTrace(before, inner, ignored, after);
        }

        @RequirePermission("customer:export")
        public ExportTrace exportThenInnerThrows() {
            List<Long> before = mapper.findAllIds();
            List<Long> observedInInner = List.of();
            try {
                readService.readByDeptThenThrow();
            } catch (InnerReadFailure ex) {
                observedInInner = ex.seenIds;
            }
            List<Long> after = mapper.findAllIds();
            return new ExportTrace(before, observedInInner, List.of(), after);
        }

        @RequirePermission("customer:export")
        public ExportTrace exportThenNestedTrustedAnyAll() {
            List<Long> before = mapper.findAllIds();
            List<Long> inner = ambiguousService.readWithTrustedAllBasis();
            List<Long> after = mapper.findAllIds();
            return new ExportTrace(before, inner, List.of(), after);
        }

        @RequirePermission("customer:export")
        public ExportTrace exportThenNestedAnyThrows() {
            List<Long> before = mapper.findAllIds();
            try {
                ambiguousService.readWithTrustedAllThenThrow();
            } catch (InnerReadFailure ignored) {
                // 预期捕获后验证外层 SELF 恢复
            }
            List<Long> after = mapper.findAllIds();
            return new ExportTrace(before, List.of(), List.of(), after);
        }
    }

    static class CustomerReadService {

        private final CustomerAopMapper mapper;

        CustomerReadService(CustomerAopMapper mapper) {
            this.mapper = mapper;
        }

        @RequirePermission("customer:read")
        public List<Long> readByDept() {
            return mapper.findAllIds();
        }

        @RequirePermission("customer:read")
        public void readByDeptThenThrow() {
            List<Long> ids = mapper.findAllIds();
            throw new InnerReadFailure(ids);
        }

        @DataPermissionIgnore
        public List<Long> tryBypassWithIgnore() {
            return mapper.findAllIds();
        }
    }

    static class CustomerWriteService {

        private final CustomerAopMapper mapper;

        CustomerWriteService(CustomerAopMapper mapper) {
            this.mapper = mapper;
        }

        @RequirePermission("customer:update")
        public int updateNote(Long id, String note) {
            return mapper.updateNoteById(id, note);
        }
    }

    static class AmbiguousCustomerService {

        private final CustomerAopMapper mapper;

        AmbiguousCustomerService(CustomerAopMapper mapper) {
            this.mapper = mapper;
        }

        @RequireAnyPermission({"customer:read", "customer:export"})
        public int updateWithoutExplicitScope(Long id, String note) {
            return mapper.updateNoteById(id, note);
        }

        @RequireAnyPermission({"customer:read", "customer:export"})
        public List<Long> readWithHandcraftedAllOnly() {
            DataScope rawAll = DataScope.builder()
                    .resourceDomain("aop_customers").dimension("all", List.of(true)).build();
            return DataScopeContext.runWithScope(rawAll, mapper::findAllIds);
        }

        @RequireAnyPermission({"customer:read", "customer:export"})
        public int updateWithHandcraftedAllOnly(Long id, String note) {
            DataScope rawAll = DataScope.builder()
                    .resourceDomain("aop_customers").dimension("all", List.of(true)).build();
            return DataScopeContext.runWithScope(rawAll, () -> mapper.updateNoteById(id, note));
        }

        @RequireAnyPermission({"customer:read", "customer:export"})
        public List<Long> readWithDeclaredBasis(String basisCode) {
            return DataScopeContext.runWithOperationBasis(basisCode, mapper::findAllIds);
        }

        @RequireAnyPermission({"customer:read", "customer:export"})
        public List<Long> readWithTrustedBasisAndHandcraftedAll(String basisCode) {
            DataScope rawAll = DataScope.builder()
                    .resourceDomain("aop_customers").dimension("all", List.of(true)).build();
            return DataScopeContext.runWithOperationBasis(basisCode,
                    () -> DataScopeContext.runWithScope(rawAll, mapper::findAllIds));
        }

        @RequireAnyPermission({"customer:read", "customer:export"})
        public int updateWithTrustedBasisAndHandcraftedAll(String basisCode, Long id, String note) {
            DataScope rawAll = DataScope.builder()
                    .resourceDomain("aop_customers").dimension("all", List.of(true)).build();
            return DataScopeContext.runWithOperationBasis(basisCode,
                    () -> DataScopeContext.runWithScope(rawAll, () -> mapper.updateNoteById(id, note)));
        }

        @RequireAnyPermission({"customer:read", "customer:export"})
        public List<Long> readWithTrustedBasisAndHandcraftedDept(String basisCode) {
            DataScope deptNarrow = DataScope.builder()
                    .resourceDomain("aop_customers").dimension("deptIds", List.of(10L)).build();
            return DataScopeContext.runWithOperationBasis(basisCode,
                    () -> DataScopeContext.runWithScope(deptNarrow, mapper::findAllIds));
        }

        @RequireAnyPermission({"customer:read", "customer:all"})
        public List<Long> readAfterConflictingBasis() {
            return DataScopeContext.runWithOperationBasis("customer:read", () -> {
                assertThat(mapper.findAllIds()).containsExactly(1L, 2L, 5L);
                assertThatThrownBy(() -> DataScopeContext.runWithOperationBasis("customer:all", mapper::findAllIds))
                        .isInstanceOf(DataPermissionException.class);
                return mapper.findAllIds();
            });
        }

        @RequireAnyPermission({"customer:update", "customer:all"})
        public int updateWithConflictingBasis(Long id) {
            return DataScopeContext.runWithOperationBasis("customer:update", () ->
                    DataScopeContext.runWithOperationBasis("customer:all", () -> mapper.updateNoteById(id, "conflict")));
        }

        @RequireAnyPermission({"customer:read", "customer:all"})
        public List<Long> readWithTrustedAllBasis() {
            return DataScopeContext.runWithOperationBasis("customer:all", mapper::findAllIds);
        }

        @RequireAnyPermission({"customer:read", "customer:all"})
        public void readWithTrustedAllThenThrow() {
            List<Long> seen = DataScopeContext.runWithOperationBasis("customer:all", mapper::findAllIds);
            throw new InnerReadFailure(seen);
        }

        public List<Long> unprotectedTaskRead() {
            return mapper.findAllIds();
        }
    }

    static class InnerReadFailure extends RuntimeException {
        final List<Long> seenIds;

        InnerReadFailure(List<Long> seenIds) {
            super("inner-read-boom");
            this.seenIds = seenIds;
        }
    }

    @Mapper
    interface CustomerAopMapper {

        @Select("select c.id from aop_customers c order by c.id")
        List<Long> findAllIds();

        @Update("update aop_customers set note = #{note} where id = #{id}")
        int updateNoteById(@Param("id") Long id, @Param("note") String note);
    }
}
