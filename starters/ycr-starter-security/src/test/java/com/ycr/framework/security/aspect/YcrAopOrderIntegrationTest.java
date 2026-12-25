package com.ycr.framework.security.aspect;

import com.ycr.framework.context.constant.YcrAspectOrder;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.autoconfigure.SecurityAutoConfiguration;
import com.ycr.framework.security.exception.ForbiddenException;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 统一 AOP 顺序与安全拒绝行为真实代理集成测试（V1.1.1 第 2.3 节）。
 */
class YcrAopOrderIntegrationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class, SecurityAutoConfiguration.class))
            .withUserConfiguration(AopTestConfig.class);

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
    }

    @Test
    @DisplayName("同代理授权通过应严格按100/200/300/400/500/Transaction从外到内执行并反向退出")
    void sameProxyAuthorizedShouldFollowUnifiedAopOrder() {
        runner.run(context -> {
            OrderRecorder recorder = context.getBean(OrderRecorder.class);
            recorder.reset();
            setUser(Set.of("order:create"));

            ProtectedTargetService target = context.getBean(ProtectedTargetService.class);
            assertThat(target.createOrder("k1")).isEqualTo("created:k1");

            assertThat(recorder.events).containsExactly(
                    "LOG:enter",
                    "RATE_LIMITER:enter",
                    "DATA_PERMISSION:enter:op=order:create",
                    "IDEMPOTENT:lock:k1",
                    "TX:begin",
                    "TARGET:createOrder:txActive=true:op=order:create",
                    "TX:commit",
                    "IDEMPOTENT:exit:k1",
                    "DATA_PERMISSION:exit",
                    "RATE_LIMITER:exit",
                    "LOG:exit");
            assertThat(recorder.occupiedIdempotentKeys).containsExactly("k1");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    @Test
    @DisplayName("同代理授权拒绝时不得进入业务、不得占幂等键且不得开启事务")
    void sameProxyUnauthorizedShouldNotExecuteTargetOccupyIdempotentOrStartTransaction() {
        runner.run(context -> {
            OrderRecorder recorder = context.getBean(OrderRecorder.class);
            recorder.reset();
            setUser(Set.of("order:read"));

            ProtectedTargetService target = context.getBean(ProtectedTargetService.class);
            assertThatThrownBy(() -> target.createOrder("k-denied"))
                    .isInstanceOf(ForbiddenException.class);

            assertThat(recorder.events).containsExactly(
                    "LOG:enter",
                    "RATE_LIMITER:enter",
                    "RATE_LIMITER:error",
                    "LOG:error");
            assertThat(recorder.occupiedIdempotentKeys).isEmpty();
            ProtectedTargetService rawTarget = AopTestUtils.getTargetObject(target);
            assertThat(rawTarget.executions.get()).isZero();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    @Test
    @DisplayName("Controller到Service跨代理调用应先完成外层授权再进入内层切面与事务")
    void crossProxyControllerToServiceShouldRespectBoundary() {
        runner.run(context -> {
            OrderRecorder recorder = context.getBean(OrderRecorder.class);
            recorder.reset();
            setUser(Set.of("order:submit"));

            OrderFacadeController controller = context.getBean(OrderFacadeController.class);
            ProtectedTargetService target = context.getBean(ProtectedTargetService.class);

            // 有外层 order:submit 但缺内层 order:create -> 进入 controller 后在 service 授权被拒，未占幂等键未开事务
            assertThatThrownBy(() -> controller.submit("k-cross-denied"))
                    .isInstanceOf(ForbiddenException.class);
            assertThat(recorder.occupiedIdempotentKeys).isEmpty();
            ProtectedTargetService rawTarget = AopTestUtils.getTargetObject(target);
            assertThat(rawTarget.executions.get()).isZero();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();

            // 同时具备内外层权限 -> 正常嵌套执行并清理
            recorder.reset();
            setUser(Set.of("order:submit", "order:create"));
            assertThat(controller.submit("k-cross-ok")).isEqualTo("created:k-cross-ok");
            assertThat(recorder.occupiedIdempotentKeys).containsExactly("k-cross-ok");
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    @Test
    @DisplayName("已存在外层事务时内层授权拒绝不执行内层业务且正常回滚外层事务")
    void existingOuterTransactionWithInnerUnauthorizedShouldRollbackOuterAndSkipInner() {
        runner.run(context -> {
            OrderRecorder recorder = context.getBean(OrderRecorder.class);
            recorder.reset();
            setUser(Set.of("order:read"));

            OuterTransactionalService outer = context.getBean(OuterTransactionalService.class);
            ProtectedTargetService target = context.getBean(ProtectedTargetService.class);

            assertThatThrownBy(() -> outer.runInOuterTransaction("k-outer-tx"))
                    .isInstanceOf(ForbiddenException.class);

            assertThat(recorder.events).containsExactly(
                    "TX:begin",
                    "LOG:enter",
                    "RATE_LIMITER:enter",
                    "RATE_LIMITER:error",
                    "LOG:error",
                    "TX:rollback");
            assertThat(recorder.occupiedIdempotentKeys).isEmpty();
            ProtectedTargetService rawTarget = AopTestUtils.getTargetObject(target);
            assertThat(rawTarget.executions.get()).isZero();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    @Test
    @DisplayName("业务异常退出时应回滚事务、释放占位并清理授权操作上下文")
    void targetExceptionShouldRollbackAndCleanContexts() {
        runner.run(context -> {
            OrderRecorder recorder = context.getBean(OrderRecorder.class);
            recorder.reset();
            setUser(Set.of("order:create"));

            ProtectedTargetService target = context.getBean(ProtectedTargetService.class);
            assertThatThrownBy(() -> target.failingCreate("k-fail"))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(recorder.events).contains(
                    "LOG:enter",
                    "RATE_LIMITER:enter",
                    "DATA_PERMISSION:enter:op=order:create",
                    "IDEMPOTENT:lock:k-fail",
                    "TX:begin",
                    "TX:rollback",
                    "IDEMPOTENT:release:k-fail",
                    "DATA_PERMISSION:error",
                    "RATE_LIMITER:error",
                    "LOG:error");
            assertThat(recorder.occupiedIdempotentKeys).isEmpty();
            assertThat(AuthorizedOperationContextHolder.current()).isNull();
        });
    }

    private void setUser(Set<String> permissions) {
        UserContext userContext = new UserContext();
        userContext.setUserId(100L);
        userContext.setPermissions(permissions);
        UserContextHolder.set(userContext);
    }

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @interface ProbeAopStack {
    }

    @Configuration
    @EnableTransactionManagement
    static class AopTestConfig {

        @Bean
        OrderRecorder orderRecorder() {
            return new OrderRecorder();
        }

        @Bean
        RecordingTransactionManager transactionManager(OrderRecorder recorder) {
            return new RecordingTransactionManager(recorder);
        }

        @Bean
        ProbeLogAspect probeLogAspect(OrderRecorder recorder) {
            return new ProbeLogAspect(recorder);
        }

        @Bean
        ProbeRateLimiterAspect probeRateLimiterAspect(OrderRecorder recorder) {
            return new ProbeRateLimiterAspect(recorder);
        }

        @Bean
        ProbeDataPermissionAspect probeDataPermissionAspect(OrderRecorder recorder) {
            return new ProbeDataPermissionAspect(recorder);
        }

        @Bean
        ProbeIdempotentAspect probeIdempotentAspect(OrderRecorder recorder) {
            return new ProbeIdempotentAspect(recorder);
        }

        @Bean
        ProtectedTargetService protectedTargetService(OrderRecorder recorder) {
            return new ProtectedTargetService(recorder);
        }

        @Bean
        OrderFacadeController orderFacadeController(ProtectedTargetService target) {
            return new OrderFacadeController(target);
        }

        @Bean
        OuterTransactionalService outerTransactionalService(ProtectedTargetService target) {
            return new OuterTransactionalService(target);
        }
    }

    static class OrderRecorder {

        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> occupiedIdempotentKeys = new ArrayList<>();

        void reset() {
            events.clear();
            occupiedIdempotentKeys.clear();
        }
    }

    static class RecordingTransactionManager extends AbstractPlatformTransactionManager {

        private final OrderRecorder recorder;

        RecordingTransactionManager(OrderRecorder recorder) {
            this.recorder = recorder;
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            recorder.events.add("TX:begin");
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

    @Aspect
    @Order(YcrAspectOrder.LOG)
    static class ProbeLogAspect {

        private final OrderRecorder recorder;

        ProbeLogAspect(OrderRecorder recorder) {
            this.recorder = recorder;
        }

        @Around("@annotation(com.ycr.framework.security.aspect.YcrAopOrderIntegrationTest.ProbeAopStack)")
        public Object around(ProceedingJoinPoint pjp) throws Throwable {
            recorder.events.add("LOG:enter");
            try {
                Object result = pjp.proceed();
                recorder.events.add("LOG:exit");
                return result;
            } catch (Throwable ex) {
                recorder.events.add("LOG:error");
                throw ex;
            }
        }
    }

    @Aspect
    @Order(YcrAspectOrder.RATE_LIMITER)
    static class ProbeRateLimiterAspect {

        private final OrderRecorder recorder;

        ProbeRateLimiterAspect(OrderRecorder recorder) {
            this.recorder = recorder;
        }

        @Around("@annotation(com.ycr.framework.security.aspect.YcrAopOrderIntegrationTest.ProbeAopStack)")
        public Object around(ProceedingJoinPoint pjp) throws Throwable {
            recorder.events.add("RATE_LIMITER:enter");
            try {
                Object result = pjp.proceed();
                recorder.events.add("RATE_LIMITER:exit");
                return result;
            } catch (Throwable ex) {
                recorder.events.add("RATE_LIMITER:error");
                throw ex;
            }
        }
    }

    @Aspect
    @Order(YcrAspectOrder.DATA_PERMISSION)
    static class ProbeDataPermissionAspect {

        private final OrderRecorder recorder;

        ProbeDataPermissionAspect(OrderRecorder recorder) {
            this.recorder = recorder;
        }

        @Around("@annotation(com.ycr.framework.security.aspect.YcrAopOrderIntegrationTest.ProbeAopStack)")
        public Object around(ProceedingJoinPoint pjp) throws Throwable {
            String op = AuthorizedOperationContextHolder.current() == null
                    ? "none"
                    : AuthorizedOperationContextHolder.current().permissionCode();
            recorder.events.add("DATA_PERMISSION:enter:op=" + op);
            try {
                Object result = pjp.proceed();
                recorder.events.add("DATA_PERMISSION:exit");
                return result;
            } catch (Throwable ex) {
                recorder.events.add("DATA_PERMISSION:error");
                throw ex;
            }
        }
    }

    @Aspect
    @Order(YcrAspectOrder.IDEMPOTENT)
    static class ProbeIdempotentAspect {

        private final OrderRecorder recorder;

        ProbeIdempotentAspect(OrderRecorder recorder) {
            this.recorder = recorder;
        }

        @Around("@annotation(com.ycr.framework.security.aspect.YcrAopOrderIntegrationTest.ProbeAopStack)")
        public Object around(ProceedingJoinPoint pjp) throws Throwable {
            String key = String.valueOf(pjp.getArgs()[0]);
            recorder.occupiedIdempotentKeys.add(key);
            recorder.events.add("IDEMPOTENT:lock:" + key);
            try {
                Object result = pjp.proceed();
                recorder.events.add("IDEMPOTENT:exit:" + key);
                return result;
            } catch (Throwable ex) {
                recorder.occupiedIdempotentKeys.remove(key);
                recorder.events.add("IDEMPOTENT:release:" + key);
                throw ex;
            }
        }
    }

    static class ProtectedTargetService {

        private final OrderRecorder recorder;
        final AtomicInteger executions = new AtomicInteger();

        ProtectedTargetService(OrderRecorder recorder) {
            this.recorder = recorder;
        }

        @ProbeAopStack
        @RequirePermission("order:create")
        @Transactional
        public String createOrder(String key) {
            executions.incrementAndGet();
            recorder.events.add("TARGET:createOrder:txActive="
                    + TransactionSynchronizationManager.isActualTransactionActive()
                    + ":op=" + AuthorizedOperationContextHolder.current().permissionCode());
            return "created:" + key;
        }

        @ProbeAopStack
        @RequirePermission("order:create")
        @Transactional
        public String failingCreate(String key) {
            executions.incrementAndGet();
            throw new IllegalStateException("business-error");
        }
    }

    static class OrderFacadeController {

        private final ProtectedTargetService target;

        OrderFacadeController(ProtectedTargetService target) {
            this.target = target;
        }

        @RequirePermission("order:submit")
        public String submit(String key) {
            return target.createOrder(key);
        }
    }

    static class OuterTransactionalService {

        private final ProtectedTargetService target;

        OuterTransactionalService(ProtectedTargetService target) {
            this.target = target;
        }

        @Transactional
        public String runInOuterTransaction(String key) {
            return target.createOrder(key);
        }
    }
}
