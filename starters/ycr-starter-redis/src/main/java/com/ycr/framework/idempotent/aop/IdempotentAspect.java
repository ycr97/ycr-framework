package com.ycr.framework.idempotent.aop;

import com.ycr.framework.context.constant.YcrAspectOrder;
import com.ycr.framework.idempotent.annotation.Idempotent;
import com.ycr.framework.idempotent.autoconfigure.IdempotentProperties;
import com.ycr.framework.idempotent.exception.IdempotentException;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionAttribute;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;

/**
 * 幂等切面 —— 基于 Redisson SETNX（{@code RBucket.trySet}）与事务边界协同（V1.1.1 第 2.2 / 2.3 节）
 *
 * <p>顺序固定为 {@link YcrAspectOrder#IDEMPOTENT}（500），位于 Spring 声明式事务（{@code LOWEST_PRECEDENCE}）外层：</p>
 * <ul>
 *     <li>无外层事务时：成功保留至 TTL；普通异常按 {@code ownerToken} 条件释放；
 *     若异常链包含 {@link TransactionException}（如同代理内部新开事务提交失败或跨代理提交异常）
 *     或同代理事务配置对该异常不回滚，则保守保留至 TTL 并记录诊断日志。</li>
 *     <li>已存在外层事务时：注册 {@link TransactionSynchronization#afterCompletion(int)}，
 *     仅确认回滚（{@code STATUS_ROLLED_BACK}）时按 {@code ownerToken} 条件释放，
 *     提交保留，{@code STATUS_UNKNOWN} 或无法登记同步回调时保守保留至 TTL 并记录诊断日志。</li>
 * </ul>
 *
 * @author ycr
 */
@Slf4j
@Aspect
@Order(YcrAspectOrder.IDEMPOTENT)
public class IdempotentAspect {

    private final RedissonClient redissonClient;
    private final MeterRegistry meterRegistry;
    private final IdempotentKeyResolver keyResolver;
    private final AnnotationTransactionAttributeSource transactionAttributeSource =
            new AnnotationTransactionAttributeSource();

    public IdempotentAspect(IdempotentProperties properties, RedissonClient redissonClient) {
        this(properties, redissonClient, null, null);
    }

    public IdempotentAspect(IdempotentProperties properties,
                            RedissonClient redissonClient,
                            MeterRegistry meterRegistry) {
        this(properties, redissonClient, meterRegistry, null);
    }

    public IdempotentAspect(IdempotentProperties properties,
                            RedissonClient redissonClient,
                            MeterRegistry meterRegistry,
                            String applicationName) {
        this.redissonClient = redissonClient;
        this.meterRegistry = meterRegistry;
        this.keyResolver = new IdempotentKeyResolver(properties, applicationName);
    }

    @Around("@annotation(idempotent)")
    public Object around(ProceedingJoinPoint joinPoint, Idempotent idempotent) throws Throwable {
        Method targetMethod = resolveTargetMethod(joinPoint);
        IdempotentKeyResolver.ResolvedKey resolvedKey = keyResolver.resolve(joinPoint, targetMethod, idempotent);
        RBucket<String> bucket = redissonClient.getBucket(resolvedKey.redisKey());
        String ownerToken = UUID.randomUUID().toString();

        if (!bucket.trySet(ownerToken, idempotent.timeout(), idempotent.unit())) {
            if (meterRegistry != null) {
                meterRegistry.counter("ycr.idempotent.rejected").increment();
            }
            throw new IdempotentException(idempotent.message());
        }

        TransactionAttribute txAttr = resolveTransactionAttribute(targetMethod, joinPoint.getTarget());
        if (shouldBindOuterTransaction(txAttr)) {
            bindSynchronization(bucket, ownerToken, resolvedKey);
            return joinPoint.proceed();
        }

        // 事务 Advisor 在内层。静默回滚或提交后回调抛错时，返回值和异常类型都不能代表事务结果。
        Runnable previous = pending.get();
        pending.set(() -> bindSynchronization(bucket, ownerToken, resolvedKey));
        try {
            return joinPoint.proceed();
        } catch (Throwable e) {
            if (pending.get() != null) {
                handleExceptionWithoutOuterTransaction(bucket, ownerToken, resolvedKey, txAttr, e);
            }
            throw e;
        } finally {
            if (previous == null) {
                pending.remove();
            } else {
                pending.set(previous);
            }
        }
    }

    private final ThreadLocal<Runnable> pending = new ThreadLocal<>();

    public TransactionExecutionListener transactionListener() {
        return new TransactionExecutionListener() {
            @Override
            public void afterBegin(TransactionExecution tx, Throwable failure) {
                Runnable bind = pending.get();
                if (bind != null && failure == null && tx.isNewTransaction()) {
                    pending.remove();
                    bind.run();
                }
            }
        };
    }

    private Method resolveTargetMethod(ProceedingJoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        Object target = joinPoint.getTarget();
        if (target == null) {
            return method;
        }
        return AopUtils.getMostSpecificMethod(method, ClassUtils.getUserClass(target));
    }

    private TransactionAttribute resolveTransactionAttribute(Method targetMethod, Object target) {
        Class<?> targetClass = target != null ? ClassUtils.getUserClass(target) : targetMethod.getDeclaringClass();
        return transactionAttributeSource.getTransactionAttribute(targetMethod, targetClass);
    }

    private boolean shouldBindOuterTransaction(TransactionAttribute txAttr) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return false;
        }
        if (txAttr == null) {
            return true;
        }
        int propagation = txAttr.getPropagationBehavior();
        // REQUIRES_NEW 与 NOT_SUPPORTED 会挂起外层事务，其副作用不随外层事务回滚
        return propagation != TransactionDefinition.PROPAGATION_REQUIRES_NEW
                && propagation != TransactionDefinition.PROPAGATION_NOT_SUPPORTED;
    }

    private void bindSynchronization(RBucket<String> bucket,
                                                     String ownerToken,
                                                     IdempotentKeyResolver.ResolvedKey resolvedKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            log.warn("幂等外层事务未启用同步回调，无法确认回滚结果，保守保留幂等键至TTL: operation={}, source={}, key={}",
                    resolvedKey.operation(), resolvedKey.source(), resolvedKey.redisKey());
            return;
        }
        try {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                        releaseQuietly(bucket, ownerToken, resolvedKey, "外层事务回滚");
                    } else if (status != TransactionSynchronization.STATUS_COMMITTED) {
                        log.warn("幂等外层事务结束状态未知(status={})，保守保留幂等键至TTL: operation={}, source={}, key={}",
                                status, resolvedKey.operation(), resolvedKey.source(), resolvedKey.redisKey());
                    }
                }
            });
        } catch (RuntimeException e) {
            log.warn("幂等注册事务同步回调失败，保守保留幂等键至TTL: operation={}, source={}, key={}",
                    resolvedKey.operation(), resolvedKey.source(), resolvedKey.redisKey(), e);
        }
    }

    private void handleExceptionWithoutOuterTransaction(RBucket<String> bucket,
                                                        String ownerToken,
                                                        IdempotentKeyResolver.ResolvedKey resolvedKey,
                                                        TransactionAttribute txAttr,
                                                        Throwable e) {
        if (containsTransactionException(e)) {
            log.warn("幂等执行捕获事务异常，提交或回滚结果不可确认，保守保留幂等键至TTL: operation={}, source={}, key={}, exception={}",
                    resolvedKey.operation(), resolvedKey.source(), resolvedKey.redisKey(),
                    e.getClass().getName(), e);
            return;
        }
        if (startsInnerTransaction(txAttr) && !txAttr.rollbackOn(e)) {
            log.warn("幂等内层事务配置不对该异常回滚，事务可能已提交，保守保留幂等键至TTL: operation={}, source={}, key={}, exception={}",
                    resolvedKey.operation(), resolvedKey.source(), resolvedKey.redisKey(),
                    e.getClass().getName(), e);
            return;
        }
        releaseQuietly(bucket, ownerToken, resolvedKey, "业务异常回滚");
    }

    private static boolean startsInnerTransaction(TransactionAttribute txAttr) {
        if (txAttr == null) {
            return false;
        }
        int propagation = txAttr.getPropagationBehavior();
        return propagation == TransactionDefinition.PROPAGATION_REQUIRED
                || propagation == TransactionDefinition.PROPAGATION_REQUIRES_NEW
                || propagation == TransactionDefinition.PROPAGATION_NESTED;
    }

    private static boolean containsTransactionException(Throwable root) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> queue = new ArrayDeque<>();
        if (root != null) {
            queue.add(root);
        }
        while (!queue.isEmpty()) {
            Throwable current = queue.poll();
            if (!visited.add(current)) {
                continue;
            }
            if (current instanceof TransactionException) {
                return true;
            }
            if (current.getCause() != null) {
                queue.add(current.getCause());
            }
            for (Throwable suppressed : current.getSuppressed()) {
                if (suppressed != null) {
                    queue.add(suppressed);
                }
            }
        }
        return false;
    }

    private void releaseQuietly(RBucket<String> bucket,
                                String ownerToken,
                                IdempotentKeyResolver.ResolvedKey resolvedKey,
                                String reason) {
        try {
            bucket.compareAndSet(ownerToken, null);
        } catch (RuntimeException releaseEx) {
            log.warn("幂等键条件释放失败({}): operation={}, source={}, key={}",
                    reason, resolvedKey.operation(), resolvedKey.source(), resolvedKey.redisKey(), releaseEx);
        }
    }
}
