package com.ycr.framework.log.aop;

import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.baomidou.mybatisplus.extension.plugins.handler.MultiDataPermissionHandler;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.data.permission.annotation.DataPermission;
import com.ycr.framework.data.permission.annotation.DataPermissionIgnore;
import com.ycr.framework.data.permission.aspect.DataPermissionAspect;
import com.ycr.framework.data.permission.autoconfigure.DataPermissionAutoConfiguration;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.CommandTypeResolver;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import com.ycr.framework.data.permission.scope.DataScopeResolver;
import org.apache.ibatis.mapping.SqlCommandType;
import com.ycr.framework.idempotent.annotation.Idempotent;
import com.ycr.framework.idempotent.aop.IdempotentAspect;
import com.ycr.framework.idempotent.autoconfigure.IdempotentAutoConfiguration;
import com.ycr.framework.log.annotation.Log;
import com.ycr.framework.log.autoconfigure.LogAutoConfiguration;
import com.ycr.framework.log.handler.LogHandler;
import com.ycr.framework.log.model.LogRecord;
import com.ycr.framework.ratelimiter.annotation.RateLimiter;
import com.ycr.framework.ratelimiter.aop.RateLimiterAspect;
import com.ycr.framework.ratelimiter.autoconfigure.RateLimiterAutoConfiguration;
import com.ycr.framework.security.annotation.RequireLogin;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.aspect.AuthorizeAspect;
import com.ycr.framework.security.autoconfigure.SecurityAutoConfiguration;
import com.ycr.framework.security.exception.ForbiddenException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.schema.Table;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RedissonClient;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P2-R4 正式生产切面全链联动集成测试：
 * 通过真实 Spring 代理串联生产 LogAspect(100) → RateLimiterAspect(200) → AuthorizeAspect(300)
 * → DataPermissionAspect(400) → IdempotentAspect(500) → Spring Transaction Advisor(LOWEST_PRECEDENCE)，
 * 零 Probe 替身，仅使用 Mock Redisson 后端、官方 LogHandler / DataScopeResolver SPI 与测试事务管理器。
 */
class ProductionAopChainIntegrationTest {

    private static final String TEST_MS_ID = "com.ycr.test.OrderMapper.selectList";

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
        InterceptorIgnoreHelper.clearIgnoreStrategy();
        DataScopeContext.clear();
    }

    private ApplicationContextRunner newRunner(ChainRecorder recorder, RedissonClient redissonClient) {
        return new ApplicationContextRunner()
                .withPropertyValues(
                        "ycr.log.async=false",
                        "ycr.data.permission.enabled=true",
                        "ycr.data.permission.governed-tables[0]=t_order")
                .withConfiguration(AutoConfigurations.of(
                        AopAutoConfiguration.class,
                        LogAutoConfiguration.class,
                        RateLimiterAutoConfiguration.class,
                        SecurityAutoConfiguration.class,
                        DataPermissionAutoConfiguration.class,
                        IdempotentAutoConfiguration.class))
                .withBean(ChainRecorder.class, () -> recorder)
                .withBean(RedissonClient.class, () -> redissonClient)
                .withUserConfiguration(ProductionChainConfig.class);
    }

    private RedissonHarness createRedissonHarness(ChainRecorder recorder) {
        RedissonClient redissonClient = mock(RedissonClient.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        @SuppressWarnings("unchecked")
        RBucket<Object> bucket = mock(RBucket.class);

        when(redissonClient.getRateLimiter(anyString())).thenReturn(rateLimiter);
        when(rateLimiter.trySetRate(any(), anyLong(), any(Duration.class))).thenReturn(true);
        when(rateLimiter.expire(any(Duration.class))).thenReturn(true);
        when(rateLimiter.tryAcquire()).thenAnswer(inv -> {
            recorder.events.add("RATE_LIMITER:op=" + currentOpCode() + ":dpIgnore=" + isDataPermissionIgnored());
            return true;
        });

        when(redissonClient.getBucket(anyString())).thenReturn(bucket);
        when(bucket.trySet(anyString(), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            recorder.events.add("IDEMPOTENT:lock:op=" + currentOpCode() + ":dpIgnore=" + isDataPermissionIgnored());
            return true;
        });
        when(bucket.compareAndSet(anyString(), isNull())).thenAnswer(inv -> {
            recorder.events.add("IDEMPOTENT:release");
            return true;
        });

        return new RedissonHarness(redissonClient, rateLimiter, bucket);
    }

    @Test
    @DisplayName("场景A：授权拒绝时真实Log记录异常、限流可执行，但真实DataPermission/Idempotent/事务与业务均未进入")
    void scenarioAUnauthorizedShouldLogAndRateLimitWithoutEnteringDataPermissionIdempotentOrTx() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);

        newRunner(recorder, redis.client).run(context -> {
            assertProductionAspectsRegistered(context);

            OrderWorkflowService service = context.getBean(OrderWorkflowService.class);
            OrderWorkflowService rawService = AopTestUtils.getTargetObject(service);

            setUser(Set.of("order:read"));
            assertThatThrownBy(() -> service.exportBypassingDataPermission("req-denied"))
                    .isInstanceOf(ForbiddenException.class);

            // 1. 真实 LogAspect 记录 500 拒绝与错误消息
            assertThat(recorder.logRecords).hasSize(1);
            LogRecord logRecord = recorder.logRecords.get(0);
            assertThat(logRecord.getStatus()).isEqualTo(500);
            assertThat(logRecord.getMethodName()).isEqualTo("exportBypassingDataPermission");
            assertThat(logRecord.getOperatorId()).isEqualTo(100L);
            assertThat(logRecord.getErrorMsg()).contains("order:export");

            // 2. 仅执行到 RateLimiter(200) 后被 AuthorizeAspect(300) 拦截，随后 LogAspect(100) 落盘
            assertThat(recorder.events).containsExactly(
                    "RATE_LIMITER:op=none:dpIgnore=false",
                    "LOG:status=500:method=exportBypassingDataPermission");
            verify(redis.bucket, never()).trySet(anyString(), anyLong(), any(TimeUnit.class));
            assertThat(recorder.dataScopeResolverInvocations.get()).isZero();
            assertThat(rawService.executions.get()).isZero();

            // 3. 线程上下文零残留
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("场景B：授权通过时按100/200/300/400/500/TX顺序执行，数据权限阶段可读到操作依据并正常清理")
    void scenarioBAuthorizedShouldExecuteAllProductionAspectsInOrderAndExposeOperationContext() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);

        newRunner(recorder, redis.client).run(context -> {
            assertProductionAspectsRegistered(context);

            OrderWorkflowService service = context.getBean(OrderWorkflowService.class);
            OrderWorkflowService rawService = AopTestUtils.getTargetObject(service);

            // B1. @DataPermissionIgnore 路径：证明真实 DataPermissionAspect(400) 在 AuthorizeAspect(300) 之后、IdempotentAspect(500) 之前生效
            setUser(Set.of("order:export", "order:query"));
            assertThat(service.exportBypassingDataPermission("req-ok")).isEqualTo("exported:req-ok");

            assertThat(recorder.events).containsExactly(
                    "RATE_LIMITER:op=none:dpIgnore=false",
                    "IDEMPOTENT:lock:op=order:export:dpIgnore=true",
                    "TX:begin:op=order:export:dpIgnore=true",
                    "TARGET:export:op=order:export:dpIgnore=true:txActive=true",
                    "TX:commit",
                    "LOG:status=200:method=exportBypassingDataPermission");
            assertThat(rawService.executions.get()).isEqualTo(1);
            assertThat(recorder.logRecords).hasSize(1);
            assertThat(recorder.logRecords.get(0).getStatus()).isEqualTo(200);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();

            // B2. @DataPermission 受治理路径：证明数据权限解析器在授权后可观察到唯一操作依据并产出真实 SQL 条件
            recorder.reset();
            DataScopeContext.clear();
            String sqlCondition = service.queryGovernedOrder("req-query");
            assertThat(sqlCondition).isEqualTo("dept_id = 42");
            assertThat(recorder.observedOperationInDataScopeResolver).containsExactly("order:query");
            assertThat(recorder.events).containsExactly(
                    "RATE_LIMITER:op=none:dpIgnore=false",
                    "IDEMPOTENT:lock:op=order:query:dpIgnore=false",
                    "TX:begin:op=order:query:dpIgnore=false",
                    "DATA_SCOPE_RESOLVER:op=order:query:dpIgnore=false",
                    "TARGET:query:op=order:query:dpIgnore=false:txActive=true",
                    "TX:commit",
                    "LOG:status=200:method=queryGovernedOrder");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("场景C：业务异常时真实Log记录异常、事务回滚、幂等释放，且操作依据与数据权限上下文彻底清理")
    void scenarioCBusinessExceptionShouldLogRollbackReleaseAndNotLeakToNextRequest() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);

        newRunner(recorder, redis.client).run(context -> {
            OrderWorkflowService service = context.getBean(OrderWorkflowService.class);

            setUser(Set.of("order:export"));
            assertThatThrownBy(() -> service.failingExport("req-boom"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("biz-boom");

            assertThat(recorder.events).containsExactly(
                    "RATE_LIMITER:op=none:dpIgnore=false",
                    "IDEMPOTENT:lock:op=order:export:dpIgnore=true",
                    "TX:begin:op=order:export:dpIgnore=true",
                    "TARGET:failingExport:op=order:export:dpIgnore=true:txActive=true",
                    "TX:rollback",
                    "IDEMPOTENT:release",
                    "LOG:status=500:method=failingExport");
            assertThat(recorder.logRecords).hasSize(1);
            assertThat(recorder.logRecords.get(0).getStatus()).isEqualTo(500);
            assertThat(recorder.logRecords.get(0).getErrorMsg()).isEqualTo("biz-boom");

            // 异常退出后线程上下文彻底清理
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
            assertThat(isDataPermissionIgnored()).isFalse();

            // 同线程后续无权限请求不受上次请求残留影响
            recorder.reset();
            setUser(Set.of("order:read"));
            assertThatThrownBy(() -> service.exportBypassingDataPermission("req-next-denied"))
                    .isInstanceOf(ForbiddenException.class);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("场景D：嵌套调用与Controller到Service跨代理应保留外层操作依据、异常恢复并遵循跨Bean真实边界")
    void scenarioDNestingAndCrossProxyShouldPreserveOuterContextAndRestoreOnFailure() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);

        newRunner(recorder, redis.client).run(context -> {
            OrderFacadeController controller = context.getBean(OrderFacadeController.class);
            OrderFacadeController rawController = AopTestUtils.getTargetObject(controller);
            assertThat(AopUtils.isAopProxy(controller)).isTrue();

            // 1. 正常嵌套：Controller(order:submit) -> Helper(@RequireLogin 保留 order:submit) -> Service(order:export + @DataPermissionIgnore) -> 恢复 order:submit
            //    P3.3 契约：外层存在活动授权操作 order:submit 时，内层 @DataPermissionIgnore 绝不得解除外层数据权限限制（dpIgnore 保持 false）
            setUser(Set.of("order:submit", "order:export"));
            List<String> trace = controller.submitWithHelperAndExport("req-nested-ok");
            assertThat(trace).containsExactly(
                    "controller-before=order:submit|depth=1",
                    "helper=order:submit|depth=1",
                    "controller-after=order:submit|depth=1");
            assertThat(recorder.events).contains("TARGET:export:op=order:export:dpIgnore=false:txActive=true");
            assertThat(recorder.logRecords).extracting(LogRecord::getMethodName)
                    .containsExactly("exportBypassingDataPermission", "submitWithHelperAndExport");
            assertThat(recorder.logRecords).allMatch(r -> r.getStatus() == 200);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();

            // 2. 内层异常：Service 抛出业务异常后，Controller catch 块中外层操作依据仍恢复为 order:submit，最外层退出后清空
            recorder.reset();
            assertThatThrownBy(() -> controller.submitWithFailingInner("req-nested-fail"))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(rawController.observedAfterInnerFailure).isEqualTo("order:submit");
            assertThat(rawController.observedDpIgnoreAfterInnerFailure).isFalse();
            assertThat(recorder.logRecords).extracting(LogRecord::getMethodName)
                    .containsExactly("failingExport", "submitWithFailingInner");
            assertThat(recorder.logRecords).allMatch(r -> r.getStatus() == 500);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    private void assertProductionAspectsRegistered(org.springframework.context.ApplicationContext context) {
        assertThat(context.getBeansOfType(LogAspect.class)).hasSize(1);
        assertThat(context.getBeansOfType(RateLimiterAspect.class)).hasSize(1);
        assertThat(context.getBeansOfType(AuthorizeAspect.class)).hasSize(1);
        assertThat(context.getBeansOfType(DataPermissionAspect.class)).hasSize(1);
        assertThat(context.getBeansOfType(IdempotentAspect.class)).hasSize(1);
    }

    private void setUser(Set<String> permissions) {
        UserContext user = new UserContext();
        user.setUserId(100L);
        user.setUsername("aop-tester");
        user.setPermissions(permissions);
        UserContextHolder.set(user);
    }

    private static String currentOpCode() {
        AuthorizedOperationContext ctx = AuthorizedOperationContextHolder.current();
        return ctx == null ? "none" : (ctx.ambiguous() ? "ambiguous" : ctx.permissionCode());
    }

    private static boolean isDataPermissionIgnored() {
        return InterceptorIgnoreHelper.willIgnoreDataPermission(TEST_MS_ID);
    }

    record RedissonHarness(RedissonClient client, RRateLimiter rateLimiter, RBucket<Object> bucket) {
    }

    static class ChainRecorder {

        final List<String> events = new CopyOnWriteArrayList<>();
        final List<LogRecord> logRecords = new CopyOnWriteArrayList<>();
        final List<String> observedOperationInDataScopeResolver = new CopyOnWriteArrayList<>();
        final AtomicInteger dataScopeResolverInvocations = new AtomicInteger();

        void reset() {
            events.clear();
            logRecords.clear();
            observedOperationInDataScopeResolver.clear();
            dataScopeResolverInvocations.set(0);
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class ProductionChainConfig {

        @Bean
        LogHandler recordingLogHandler(ChainRecorder recorder) {
            return record -> {
                recorder.logRecords.add(record);
                recorder.events.add("LOG:status=" + record.getStatus() + ":method=" + record.getMethodName());
            };
        }

        @Bean
        CommandTypeResolver selectCommandTypeResolver() {
            return mappedStatementId -> SqlCommandType.SELECT;
        }

        @Bean
        DataScopeResolver recordingDataScopeResolver(ChainRecorder recorder) {
            return () -> {
                recorder.dataScopeResolverInvocations.incrementAndGet();
                String op = currentOpCode();
                recorder.observedOperationInDataScopeResolver.add(op);
                recorder.events.add("DATA_SCOPE_RESOLVER:op=" + op + ":dpIgnore=" + isDataPermissionIgnored());
                return DataScope.builder().dimension("dept", Set.of(42L)).build();
            };
        }

        @Bean
        DataPermissionRule orderDataPermissionRule() {
            return new DataPermissionRule() {
                @Override
                public String table() {
                    return "t_order";
                }

                @Override
                public Predicate predicate(DataScope scope) {
                    var deptIds = scope.values("dept");
                    if (deptIds.isEmpty()) {
                        return Predicate.deny();
                    }
                    return Predicate.eq("dept_id", deptIds.iterator().next());
                }
            };
        }

        @Bean
        RecordingTransactionManager transactionManager(ChainRecorder recorder) {
            return new RecordingTransactionManager(recorder);
        }

        @Bean
        OrderWorkflowService orderWorkflowService(ChainRecorder recorder,
                                                  MultiDataPermissionHandler dataPermissionSqlHandler) {
            return new OrderWorkflowService(recorder, dataPermissionSqlHandler);
        }

        @Bean
        OrderHelperService orderHelperService() {
            return new OrderHelperService();
        }

        @Bean
        OrderFacadeController orderFacadeController(OrderHelperService helper, OrderWorkflowService workflow) {
            return new OrderFacadeController(helper, workflow);
        }
    }

    static class RecordingTransactionManager extends AbstractPlatformTransactionManager {

        private final ChainRecorder recorder;

        RecordingTransactionManager(ChainRecorder recorder) {
            this.recorder = recorder;
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            recorder.events.add("TX:begin:op=" + currentOpCode() + ":dpIgnore=" + isDataPermissionIgnored());
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            recorder.events.add("TX:commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            recorder.events.add("TX:rollback");
        }
    }

    static class OrderWorkflowService {

        private final ChainRecorder recorder;
        private final MultiDataPermissionHandler dataPermissionSqlHandler;
        final AtomicInteger executions = new AtomicInteger();

        OrderWorkflowService(ChainRecorder recorder, MultiDataPermissionHandler dataPermissionSqlHandler) {
            this.recorder = recorder;
            this.dataPermissionSqlHandler = dataPermissionSqlHandler;
        }

        @Log(value = "导出订单（忽略数据权限）", module = "order")
        @RateLimiter(name = "order-export", rate = 20, interval = 1, unit = TimeUnit.SECONDS)
        @RequirePermission("order:export")
        @DataPermissionIgnore
        @Idempotent(key = "#requestId", timeout = 30, unit = TimeUnit.SECONDS)
        @Transactional
        public String exportBypassingDataPermission(String requestId) {
            executions.incrementAndGet();
            recorder.events.add("TARGET:export:op=" + currentOpCode()
                    + ":dpIgnore=" + isDataPermissionIgnored()
                    + ":txActive=" + TransactionSynchronizationManager.isActualTransactionActive());
            return "exported:" + requestId;
        }

        @Log(value = "受治理订单查询", module = "order")
        @RateLimiter(name = "order-query", rate = 20, interval = 1, unit = TimeUnit.SECONDS)
        @RequirePermission("order:query")
        @DataPermission
        @Idempotent(key = "#requestId", timeout = 30, unit = TimeUnit.SECONDS)
        @Transactional
        public String queryGovernedOrder(String requestId) {
            executions.incrementAndGet();
            Expression sqlSegment = dataPermissionSqlHandler.getSqlSegment(new Table("t_order"), null, TEST_MS_ID);
            recorder.events.add("TARGET:query:op=" + currentOpCode()
                    + ":dpIgnore=" + isDataPermissionIgnored()
                    + ":txActive=" + TransactionSynchronizationManager.isActualTransactionActive());
            return sqlSegment == null ? "" : sqlSegment.toString();
        }

        @Log(value = "失败导出", module = "order")
        @RateLimiter(name = "order-fail", rate = 20, interval = 1, unit = TimeUnit.SECONDS)
        @RequirePermission("order:export")
        @DataPermissionIgnore
        @Idempotent(key = "#requestId", timeout = 30, unit = TimeUnit.SECONDS)
        @Transactional
        public String failingExport(String requestId) {
            executions.incrementAndGet();
            recorder.events.add("TARGET:failingExport:op=" + currentOpCode()
                    + ":dpIgnore=" + isDataPermissionIgnored()
                    + ":txActive=" + TransactionSynchronizationManager.isActualTransactionActive());
            throw new IllegalStateException("biz-boom");
        }
    }

    static class OrderHelperService {

        @RequireLogin
        public String readOuterContext() {
            return "helper=" + currentOpCode() + "|depth=" + AuthorizedOperationContextHolder.stack().size();
        }
    }

    static class OrderFacadeController {

        private final OrderHelperService helper;
        private final OrderWorkflowService workflow;
        String observedAfterInnerFailure;
        boolean observedDpIgnoreAfterInnerFailure;

        OrderFacadeController(OrderHelperService helper, OrderWorkflowService workflow) {
            this.helper = helper;
            this.workflow = workflow;
        }

        @Log(value = "提交并导出订单", module = "order-facade")
        @RequirePermission("order:submit")
        public List<String> submitWithHelperAndExport(String requestId) {
            List<String> trace = new ArrayList<>();
            trace.add("controller-before=" + currentOpCode() + "|depth=" + AuthorizedOperationContextHolder.stack().size());
            trace.add(helper.readOuterContext());
            workflow.exportBypassingDataPermission(requestId);
            trace.add("controller-after=" + currentOpCode() + "|depth=" + AuthorizedOperationContextHolder.stack().size());
            return trace;
        }

        @Log(value = "提交并触发内层异常", module = "order-facade")
        @RequirePermission("order:submit")
        public void submitWithFailingInner(String requestId) {
            try {
                workflow.failingExport(requestId);
            } catch (IllegalStateException ex) {
                observedAfterInnerFailure = currentOpCode();
                observedDpIgnoreAfterInnerFailure = isDataPermissionIgnored();
                throw ex;
            }
        }
    }
}
