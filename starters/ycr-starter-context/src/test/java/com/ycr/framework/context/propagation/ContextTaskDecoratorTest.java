package com.ycr.framework.context.propagation;

import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContextTaskDecoratorTest {

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
        MDC.clear();
    }

    @Test
    @DisplayName("应按任务传播本地用户租户授权操作与MDC并在线程池复用与异常后彻底清理")
    void shouldPropagateRestoreAndClearAcrossThreadPoolAndExceptions() throws Exception {
        setContext(1001L, 2001L, "customer:read", "trace-1");

        ContextTaskDecorator decorator = new ContextTaskDecorator(List.of(new CoreThreadContextAccessor()));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        AtomicReference<ObservedContext> observed = new AtomicReference<>();
        try {
            executor.submit(decorator.decorate(() -> observed.set(observe())))
                    .get(5, TimeUnit.SECONDS);
            assertThat(observed.get()).isEqualTo(new ObservedContext(1001L, 2001L, "customer:read", "trace-1"));

            // 线程池复用后无任何残留
            assertThat(executor.submit(this::observe).get(5, TimeUnit.SECONDS))
                    .isEqualTo(new ObservedContext(null, null, null, null));

            // 任务内部抛异常后也必须还原执行线程原状态
            Runnable failing = decorator.decorate(() -> {
                throw new IllegalStateException("async-boom");
            });
            assertThatThrownBy(() -> executor.submit(failing).get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(executor.submit(this::observe).get(5, TimeUnit.SECONDS))
                    .isEqualTo(new ObservedContext(null, null, null, null));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("嵌套任务装饰应恢复外层上下文且虚拟线程不得残留上下文")
    void shouldRestoreNestedContextAndCleanUpOnVirtualThreads() throws Exception {
        ContextTaskDecorator decorator = new ContextTaskDecorator(List.of(new CoreThreadContextAccessor()));

        // 1. 嵌套恢复（同线程内执行内层已捕获任务后恢复外层）
        setContext(1001L, 2001L, "outer:op", "trace-outer");
        Runnable innerTask;
        {
            setContext(1002L, 2002L, "inner:op", "trace-inner");
            innerTask = decorator.decorate(() ->
                    assertThat(observe()).isEqualTo(new ObservedContext(1002L, 2002L, "inner:op", "trace-inner")));
        }
        setContext(1001L, 2001L, "outer:op", "trace-outer");
        innerTask.run();
        assertThat(observe()).isEqualTo(new ObservedContext(1001L, 2001L, "outer:op", "trace-outer"));

        // 2. Java 21 虚拟线程传播与清理
        AtomicReference<ObservedContext> vtObserved = new AtomicReference<>();
        AtomicReference<ObservedContext> vtAfterRun = new AtomicReference<>();
        try (ExecutorService vtExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            Runnable decorated = decorator.decorate(() -> vtObserved.set(observe()));
            vtExecutor.submit(() -> {
                decorated.run();
                vtAfterRun.set(observe());
            }).get(5, TimeUnit.SECONDS);
        }
        assertThat(vtObserved.get()).isEqualTo(new ObservedContext(1001L, 2001L, "outer:op", "trace-outer"));
        assertThat(vtAfterRun.get()).isEqualTo(new ObservedContext(null, null, null, null));

        // 3. 普通新建子线程不依赖 InheritableThreadLocal 自动继承敏感业务身份
        AtomicReference<ObservedContext> rawChildObserved = new AtomicReference<>();
        Thread child = new Thread(() -> rawChildObserved.set(observe()));
        child.start();
        child.join(5000);
        assertThat(rawChildObserved.get()).isEqualTo(new ObservedContext(null, null, null, null));
    }

    private void setContext(Long userId, Long tenantId, String operationCode, String traceId) {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        AuthorizedOperationContextHolder.clear();
        MDC.clear();

        UserContext user = new UserContext();
        user.setUserId(userId);
        TenantContext tenant = new TenantContext();
        tenant.setTenantId(tenantId);
        UserContextHolder.set(user);
        TenantContextHolder.set(tenant);
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique(operationCode));
        MDC.put("traceId", traceId);
    }

    private ObservedContext observe() {
        AuthorizedOperationContext op = AuthorizedOperationContextHolder.current();
        return new ObservedContext(UserContextHolder.getUserId(), TenantContextHolder.getTenantId(),
                op == null ? null : op.permissionCode(), MDC.get("traceId"));
    }

    private record ObservedContext(Long userId, Long tenantId, String operationCode, String traceId) {
    }
}
