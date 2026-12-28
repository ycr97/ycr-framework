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
import com.ycr.framework.idempotent.exception.IdempotentException;
import com.ycr.framework.log.annotation.Log;
import com.ycr.framework.log.autoconfigure.LogAutoConfiguration;
import com.ycr.framework.log.handler.LogHandler;
import com.ycr.framework.log.model.LogRecord;
import com.ycr.framework.ratelimiter.annotation.RateLimiter;
import com.ycr.framework.ratelimiter.aop.RateLimiterAspect;
import com.ycr.framework.ratelimiter.autoconfigure.RateLimiterAutoConfiguration;
import com.ycr.framework.ratelimiter.exception.RateLimiterException;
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
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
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
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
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
        when(rateLimiter.tryAcquire()).thenAnswer(inv -> {
            recorder.events.add("RATE_LIMITER:op=" + currentOpCode() + ":dpIgnore=" + isDataPermissionIgnored());
            return true;
        });

        when(redissonClient.getBucket(anyString())).thenReturn(bucket);
        when(bucket.trySet(anyString(), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            recorder.lastIdempotentOwner.set(inv.getArgument(0));
            recorder.events.add("IDEMPOTENT:lock:op=" + currentOpCode() + ":dpIgnore=" + isDataPermissionIgnored());
            return true;
        });
        when(bucket.compareAndSet(anyString(), isNull())).thenAnswer(inv -> {
            recorder.lastReleasedOwner.set(inv.getArgument(0));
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
            assertThat(logRecord.getErrorMsg()).isEqualTo("ForbiddenException");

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
            assertThat(recorder.logRecords.get(0).getErrorMsg()).isEqualTo("IllegalStateException");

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

    @Test
    @DisplayName("场景E：同代理内层提交异常时Log应记录500且幂等键保留不释放")
    void scenarioESameProxyCommitExceptionShouldLog500AndRetainIdempotentKey() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);

        newRunner(recorder, redis.client).run(context -> {
            OrderWorkflowService service = context.getBean(OrderWorkflowService.class);
            RecordingTransactionManager txManager = context.getBean(RecordingTransactionManager.class);
            txManager.failNextCommitWith(new TransactionSystemException("inner-commit-boom"));

            setUser(Set.of("order:export"));
            assertThatThrownBy(() -> service.exportBypassingDataPermission("req-same-proxy-commit-fail"))
                    .isInstanceOf(TransactionSystemException.class)
                    .hasMessage("inner-commit-boom");

            // 1. Log(100) 位于事务外侧，必须捕获提交异常并按 500 落盘
            assertThat(recorder.logRecords).hasSize(1);
            LogRecord logRecord = recorder.logRecords.get(0);
            assertThat(logRecord.getStatus()).isEqualTo(500);
            assertThat(logRecord.getMethodName()).isEqualTo("exportBypassingDataPermission");
            assertThat(logRecord.getErrorMsg()).isEqualTo("TransactionSystemException");

            // 2. 提交异常时数据库状态不确定，幂等键必须保留不释放
            verify(redis.bucket).trySet(anyString(), anyLong(), any(TimeUnit.class));
            verify(redis.bucket, never()).compareAndSet(anyString(), isNull());
            assertThat(recorder.events).containsExactly(
                    "RATE_LIMITER:op=none:dpIgnore=false",
                    "IDEMPOTENT:lock:op=order:export:dpIgnore=true",
                    "TX:begin:op=order:export:dpIgnore=true",
                    "TARGET:export:op=order:export:dpIgnore=true:txActive=true",
                    "TX:commit-failed:TransactionSystemException",
                    "LOG:status=500:method=exportBypassingDataPermission");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("场景F：跨代理外层事务提交时Log延后至afterCompletion记200且幂等键保留")
    void scenarioFCrossProxyOuterCommitShouldDeferLogAndRetainIdempotentKey() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);

        newRunner(recorder, redis.client).run(context -> {
            OuterTransactionalOrderFacade outerFacade = context.getBean(OuterTransactionalOrderFacade.class);
            OuterTransactionalOrderFacade rawOuter = AopTestUtils.getTargetObject(outerFacade);
            assertThat(AopUtils.isAopProxy(outerFacade)).isTrue();

            setUser(Set.of("order:export"));
            assertThat(outerFacade.commitAfterInnerExport("req-outer-commit"))
                    .isEqualTo("exported:req-outer-commit");

            // 内层方法返回时尚未提交，审计日志延后至外层事务提交后才落盘
            assertThat(rawOuter.logEmittedBeforeOuterCompletion).isFalse();
            assertThat(recorder.logRecords).hasSize(1);
            assertThat(recorder.logRecords.get(0).getStatus()).isEqualTo(200);
            assertThat(recorder.logRecords.get(0).getErrorMsg()).isNull();
            assertThat(recorder.logRecords.get(0).getMethodName()).isEqualTo("exportBypassingDataPermission");

            // 外层提交成功后幂等键保留
            verify(redis.bucket).trySet(anyString(), anyLong(), any(TimeUnit.class));
            verify(redis.bucket, never()).compareAndSet(anyString(), isNull());
            assertThat(recorder.events).containsExactly(
                    "TX:begin:op=none:dpIgnore=false",
                    "RATE_LIMITER:op=none:dpIgnore=false",
                    "IDEMPOTENT:lock:op=order:export:dpIgnore=true",
                    "TARGET:export:op=order:export:dpIgnore=true:txActive=true",
                    "TX:commit",
                    "LOG:status=200:method=exportBypassingDataPermission");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("场景G：跨代理外层事务回滚时虽内层已返回但Log记500且幂等键按owner条件释放")
    void scenarioGCrossProxyOuterRollbackShouldLog500AndReleaseIdempotentKeyByOwner() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);

        newRunner(recorder, redis.client).run(context -> {
            OuterTransactionalOrderFacade outerFacade = context.getBean(OuterTransactionalOrderFacade.class);
            OuterTransactionalOrderFacade rawOuter = AopTestUtils.getTargetObject(outerFacade);

            setUser(Set.of("order:export"));
            assertThatThrownBy(() -> outerFacade.rollbackAfterInnerExport("req-outer-rollback"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("outer-rollback");

            // 内层返回时未提前落盘，外层回滚后按 500 落盘
            assertThat(rawOuter.logEmittedBeforeOuterCompletion).isFalse();
            assertThat(recorder.logRecords).hasSize(1);
            LogRecord logRecord = recorder.logRecords.get(0);
            assertThat(logRecord.getStatus()).isEqualTo(500);
            assertThat(logRecord.getMethodName()).isEqualTo("exportBypassingDataPermission");
            assertThat(logRecord.getErrorMsg()).contains("回滚");

            // 外层回滚后按原占键 owner token 条件释放幂等键
            String ownerToken = recorder.lastIdempotentOwner.get();
            assertThat(ownerToken).isNotBlank();
            verify(redis.bucket).compareAndSet(ownerToken, null);
            assertThat(recorder.lastReleasedOwner.get()).isEqualTo(ownerToken);

            int rollbackIdx = recorder.events.indexOf("TX:rollback");
            int releaseIdx = recorder.events.indexOf("IDEMPOTENT:release");
            int logIdx = recorder.events.indexOf("LOG:status=500:method=exportBypassingDataPermission");
            assertThat(rollbackIdx).isGreaterThan(0);
            assertThat(releaseIdx).isGreaterThan(rollbackIdx);
            assertThat(logIdx).isGreaterThan(rollbackIdx);
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("场景H：跨代理外层事务提交异常产生UNKNOWN时Log记500且幂等键保留")
    void scenarioHCrossProxyOuterCommitUnknownShouldLog500AndRetainIdempotentKey() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);

        newRunner(recorder, redis.client).run(context -> {
            OuterTransactionalOrderFacade outerFacade = context.getBean(OuterTransactionalOrderFacade.class);
            OuterTransactionalOrderFacade rawOuter = AopTestUtils.getTargetObject(outerFacade);
            RecordingTransactionManager txManager = context.getBean(RecordingTransactionManager.class);
            txManager.failNextCommitWith(new TransactionSystemException("outer-commit-boom"));

            setUser(Set.of("order:export"));
            assertThatThrownBy(() -> outerFacade.commitAfterInnerExport("req-outer-unknown"))
                    .isInstanceOf(TransactionSystemException.class)
                    .hasMessage("outer-commit-boom");

            // 提交异常触发 afterCompletion(STATUS_UNKNOWN)：Log 不能判成功，幂等键必须保留
            assertThat(rawOuter.logEmittedBeforeOuterCompletion).isFalse();
            assertThat(recorder.logRecords).hasSize(1);
            LogRecord logRecord = recorder.logRecords.get(0);
            assertThat(logRecord.getStatus()).isEqualTo(500);
            assertThat(logRecord.getMethodName()).isEqualTo("exportBypassingDataPermission");
            assertThat(logRecord.getErrorMsg()).contains("未知");

            verify(redis.bucket).trySet(anyString(), anyLong(), any(TimeUnit.class));
            verify(redis.bucket, never()).compareAndSet(anyString(), isNull());
            assertThat(recorder.events).containsExactly(
                    "TX:begin:op=none:dpIgnore=false",
                    "RATE_LIMITER:op=none:dpIgnore=false",
                    "IDEMPOTENT:lock:op=order:export:dpIgnore=true",
                    "TARGET:export:op=order:export:dpIgnore=true:txActive=true",
                    "TX:commit-failed:TransactionSystemException",
                    "LOG:status=500:method=exportBypassingDataPermission");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("场景I：限流拒绝时Log记500且不占幂等键、不进入授权数据权限与事务")
    void scenarioIRateLimiterRejectionShouldLog500WithoutOccupyingIdempotentKey() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);
        doAnswer(inv -> {
            recorder.events.add("RATE_LIMITER:rejected");
            return false;
        }).when(redis.rateLimiter).tryAcquire();

        newRunner(recorder, redis.client).run(context -> {
            OrderWorkflowService service = context.getBean(OrderWorkflowService.class);
            OrderWorkflowService rawService = AopTestUtils.getTargetObject(service);

            setUser(Set.of("order:export"));
            assertThatThrownBy(() -> service.exportBypassingDataPermission("req-rate-limited"))
                    .isInstanceOf(RateLimiterException.class);

            assertThat(recorder.logRecords).hasSize(1);
            assertThat(recorder.logRecords.get(0).getStatus()).isEqualTo(500);
            assertThat(recorder.logRecords.get(0).getMethodName()).isEqualTo("exportBypassingDataPermission");
            verify(redis.bucket, never()).trySet(anyString(), anyLong(), any(TimeUnit.class));
            assertThat(rawService.executions.get()).isZero();
            assertThat(recorder.events).containsExactly(
                    "RATE_LIMITER:rejected",
                    "LOG:status=500:method=exportBypassingDataPermission");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("场景J：幂等重复拒绝时Log记500、不进入事务且不误删原占键")
    void scenarioJIdempotentDuplicateRejectionShouldLog500WithoutEnteringTxOrReleasingOwner() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);
        doAnswer(inv -> {
            recorder.events.add("IDEMPOTENT:rejected");
            return false;
        }).when(redis.bucket).trySet(anyString(), anyLong(), any(TimeUnit.class));

        newRunner(recorder, redis.client).run(context -> {
            OrderWorkflowService service = context.getBean(OrderWorkflowService.class);
            OrderWorkflowService rawService = AopTestUtils.getTargetObject(service);

            setUser(Set.of("order:export"));
            assertThatThrownBy(() -> service.exportBypassingDataPermission("req-dup"))
                    .isInstanceOf(IdempotentException.class);

            assertThat(recorder.logRecords).hasSize(1);
            assertThat(recorder.logRecords.get(0).getStatus()).isEqualTo(500);
            assertThat(recorder.logRecords.get(0).getMethodName()).isEqualTo("exportBypassingDataPermission");
            verify(redis.bucket, never()).compareAndSet(anyString(), isNull());
            assertThat(rawService.executions.get()).isZero();
            assertThat(recorder.events).containsExactly(
                    "RATE_LIMITER:op=none:dpIgnore=false",
                    "IDEMPOTENT:rejected",
                    "LOG:status=500:method=exportBypassingDataPermission");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
            assertThat(isDataPermissionIgnored()).isFalse();
        });
    }

    @Test
    @DisplayName("同代理正常返回但事务标记回滚时应释放占位且不能记成功")
    void silentRollbackMustReleaseOwnerAndFailAudit() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);
        newRunner(recorder, redis.client).run(context -> {
            setUser(Set.of("order:export"));
            context.getBean(OrderWorkflowService.class).completionProbe("rollback");
            assertThat(recorder.events).contains("TX:rollback");
            verify(redis.bucket).compareAndSet(recorder.lastIdempotentOwner.get(), null);
            assertThat(recorder.logRecords).singleElement().extracting(LogRecord::getStatus).isEqualTo(500);
        });
    }

    @Test
    @DisplayName("提交后回调抛普通运行时异常也不能释放已提交占位")
    void afterCommitFailureMustNotReleaseCommittedOwner() {
        ChainRecorder recorder = new ChainRecorder();
        RedissonHarness redis = createRedissonHarness(recorder);
        newRunner(recorder, redis.client).run(context -> {
            setUser(Set.of("order:export"));
            assertThatThrownBy(() -> context.getBean(OrderWorkflowService.class).completionProbe("committed"))
                    .hasMessage("after commit");
            assertThat(recorder.events).contains("TX:commit");
            verify(redis.bucket, never()).compareAndSet(anyString(), isNull());
            assertThat(recorder.logRecords).singleElement().extracting(LogRecord::getStatus).isEqualTo(500);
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
        final AtomicReference<String> lastIdempotentOwner = new AtomicReference<>();
        final AtomicReference<String> lastReleasedOwner = new AtomicReference<>();

        void reset() {
            events.clear();
            logRecords.clear();
            observedOperationInDataScopeResolver.clear();
            dataScopeResolverInvocations.set(0);
            lastIdempotentOwner.set(null);
            lastReleasedOwner.set(null);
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
        RecordingTransactionManager transactionManager(ChainRecorder recorder,
                List<org.springframework.transaction.TransactionExecutionListener> listeners) {
            var manager = new RecordingTransactionManager(recorder);
            listeners.forEach(manager::addListener);
            return manager;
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

        @Bean
        OuterTransactionalOrderFacade outerTransactionalOrderFacade(OrderWorkflowService workflow,
                                                                    ChainRecorder recorder) {
            return new OuterTransactionalOrderFacade(workflow, recorder);
        }
    }

    static class RecordingTransactionManager extends AbstractPlatformTransactionManager {

        private final ChainRecorder recorder;
        private final ThreadLocal<TxObject> currentTx = new ThreadLocal<>();
        private volatile RuntimeException nextCommitException;

        RecordingTransactionManager(ChainRecorder recorder) {
            this.recorder = recorder;
        }

        void failNextCommitWith(RuntimeException exception) {
            this.nextCommitException = exception;
        }

        @Override
        protected Object doGetTransaction() {
            TxObject existing = currentTx.get();
            return existing != null ? existing : new TxObject();
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return ((TxObject) transaction).active;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            TxObject tx = (TxObject) transaction;
            tx.active = true;
            currentTx.set(tx);
            recorder.events.add("TX:begin:op=" + currentOpCode() + ":dpIgnore=" + isDataPermissionIgnored());
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            RuntimeException ex = this.nextCommitException;
            this.nextCommitException = null;
            if (ex != null) {
                recorder.events.add("TX:commit-failed:" + ex.getClass().getSimpleName());
                throw ex;
            }
            recorder.events.add("TX:commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            recorder.events.add("TX:rollback");
        }

        @Override
        protected void doSetRollbackOnly(DefaultTransactionStatus status) {
            ((TxObject) status.getTransaction()).rollbackOnly = true;
        }

        @Override
        protected Object doSuspend(Object transaction) {
            TxObject suspended = currentTx.get();
            currentTx.remove();
            return suspended;
        }

        @Override
        protected void doResume(Object transaction, Object suspendedResources) {
            if (suspendedResources instanceof TxObject tx) {
                currentTx.set(tx);
            }
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            TxObject tx = (TxObject) transaction;
            tx.active = false;
            tx.rollbackOnly = false;
            currentTx.remove();
        }

        static final class TxObject implements SmartTransactionObject {
            boolean active;
            boolean rollbackOnly;

            @Override
            public boolean isRollbackOnly() {
                return rollbackOnly;
            }

            @Override
            public void flush() {
                // 测试事务管理器无需刷新缓冲
            }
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

        @Log("事务完成探针")
        @RequirePermission("order:export")
        @Idempotent(key = "#requestId")
        @Transactional
        public void completionProbe(String requestId) {
            if ("rollback".equals(requestId)) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                return;
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw new IllegalStateException("after commit");
                }
            });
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

    /** 跨代理外层事务编排门面，用于验证外层事务提交、回滚与提交异常对内层切面链的影响 */
    static class OuterTransactionalOrderFacade {

        private final OrderWorkflowService workflow;
        private final ChainRecorder recorder;
        boolean logEmittedBeforeOuterCompletion;

        OuterTransactionalOrderFacade(OrderWorkflowService workflow, ChainRecorder recorder) {
            this.workflow = workflow;
            this.recorder = recorder;
        }

        @Transactional
        public String commitAfterInnerExport(String requestId) {
            String result = workflow.exportBypassingDataPermission(requestId);
            logEmittedBeforeOuterCompletion = !recorder.logRecords.isEmpty();
            return result;
        }

        @Transactional
        public void rollbackAfterInnerExport(String requestId) {
            workflow.exportBypassingDataPermission(requestId);
            logEmittedBeforeOuterCompletion = !recorder.logRecords.isEmpty();
            throw new IllegalStateException("outer-rollback");
        }
    }
}
