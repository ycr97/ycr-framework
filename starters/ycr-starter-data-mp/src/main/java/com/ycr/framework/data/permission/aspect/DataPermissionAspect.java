package com.ycr.framework.data.permission.aspect;

import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.ycr.framework.context.constant.YcrAspectOrder;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.data.permission.annotation.DataPermission;
import com.ycr.framework.data.permission.annotation.DataPermissionIgnore;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 数据权限注解切面（V1.1.1 §6.3）。
 *
 * <p>核心语义：</p>
 * <ol>
 *     <li>进入时完整保存当前线程已有的 {@link IgnoreStrategy}，退出（含异常退出）时恢复进入前真实状态，
 *         严禁直接清空而破坏外层忽略策略或其他 MyBatis-Plus 插件忽略标志（如 {@code tenantLine}、{@code blockAttack}）；</li>
 *     <li>方法级 {@link DataPermission} 保留无参重新启用过滤语义，可在外层 {@link DataPermissionIgnore} 内恢复过滤，
 *         并在退出时还原外层忽略态；</li>
 *     <li>内层 {@link DataPermissionIgnore} 绝不得解除已激活的外层数据权限限制（外层活动授权操作帧、外层显式
 *         {@link DataPermission} 或外层显式 {@link DataScopeContext#push} 范围）；</li>
 *     <li>绝不修改租户插件忽略标志。</li>
 * </ol>
 *
 * @author ycr
 */
@Aspect
@Order(YcrAspectOrder.DATA_PERMISSION)
public class DataPermissionAspect {

    private static final String SNAPSHOT_PROBE_KEY = "__ycr_ignore_strategy_snapshot__";

    @Around(
            "@annotation(com.ycr.framework.data.permission.annotation.DataPermission) "
                    + "|| @annotation(com.ycr.framework.data.permission.annotation.DataPermissionIgnore) "
                    + "|| @within(com.ycr.framework.data.permission.annotation.DataPermission) "
                    + "|| @within(com.ycr.framework.data.permission.annotation.DataPermissionIgnore)"
    )
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        Method specificMethod = resolveSpecificMethod(joinPoint);
        Class<?> targetClass = resolveTargetClass(joinPoint, specificMethod);
        Decision decision = decide(specificMethod, targetClass);
        IgnoreStrategy previous = snapshotCurrentStrategy();

        if (decision == Decision.IGNORE) {
            if (hasActiveOuterRestriction(specificMethod, previous)) {
                // 外层已存在有效数据权限限制：内层 @DataPermissionIgnore 绝不得解除外层约束
                return joinPoint.proceed();
            }
            IgnoreStrategy next = copyWithDataPermission(previous, Boolean.TRUE);
            InterceptorIgnoreHelper.handle(next);
            try {
                return joinPoint.proceed();
            } finally {
                restoreStrategy(previous);
            }
        }

        if (decision == Decision.ENFORCE) {
            boolean modifiedStrategy = previous != null && Boolean.TRUE.equals(previous.getDataPermission());
            if (modifiedStrategy) {
                InterceptorIgnoreHelper.handle(copyWithDataPermission(previous, Boolean.FALSE));
            }
            DataScopeContext.enterEnforced();
            try {
                return joinPoint.proceed();
            } finally {
                DataScopeContext.exitEnforced();
                if (modifiedStrategy) {
                    restoreStrategy(previous);
                }
            }
        }

        return joinPoint.proceed();
    }

    private boolean hasActiveOuterRestriction(Method specificMethod, IgnoreStrategy previous) {
        if (DataScopeContext.isEnforcedActive()
                || DataScopeContext.hasExplicitFrames()
                || DataScopeContext.hasTaskAuthorities()) {
            return true;
        }
        if (previous != null && Boolean.TRUE.equals(previous.getDataPermission())) {
            // 外层本身已显式忽略数据权限，且未进入过重新启用的 @DataPermission 帧
            return false;
        }
        return AuthorizedOperationContextHolder.hasOuterOperation(specificMethod);
    }

    private Decision decide(Method specificMethod, Class<?> targetClass) {
        if (AnnotatedElementUtils.hasAnnotation(specificMethod, DataPermissionIgnore.class)) {
            return Decision.IGNORE;
        }
        if (AnnotatedElementUtils.hasAnnotation(specificMethod, DataPermission.class)) {
            return Decision.ENFORCE;
        }
        if (AnnotatedElementUtils.hasAnnotation(targetClass, DataPermissionIgnore.class)) {
            return Decision.IGNORE;
        }
        if (AnnotatedElementUtils.hasAnnotation(targetClass, DataPermission.class)) {
            return Decision.ENFORCE;
        }
        return Decision.DEFAULT;
    }

    private Method resolveSpecificMethod(ProceedingJoinPoint joinPoint) {
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        Class<?> targetClass = joinPoint.getTarget() != null
                ? joinPoint.getTarget().getClass()
                : method.getDeclaringClass();
        return AopUtils.getMostSpecificMethod(method, targetClass);
    }

    private Class<?> resolveTargetClass(ProceedingJoinPoint joinPoint, Method specificMethod) {
        return joinPoint.getTarget() != null
                ? joinPoint.getTarget().getClass()
                : specificMethod.getDeclaringClass();
    }

    private IgnoreStrategy snapshotCurrentStrategy() {
        if (!InterceptorIgnoreHelper.hasIgnoreStrategy()) {
            return null;
        }
        AtomicReference<IgnoreStrategy> current = new AtomicReference<>();
        InterceptorIgnoreHelper.willIgnore(SNAPSHOT_PROBE_KEY, strategy -> {
            current.set(strategy);
            return Boolean.FALSE;
        });
        return current.get();
    }

    private IgnoreStrategy copyWithDataPermission(IgnoreStrategy source, Boolean dataPermission) {
        IgnoreStrategy.IgnoreStrategyBuilder builder = IgnoreStrategy.builder();
        if (source != null) {
            builder.tenantLine(source.getTenantLine());
            builder.dynamicTableName(source.getDynamicTableName());
            builder.blockAttack(source.getBlockAttack());
            builder.illegalSql(source.getIllegalSql());
            if (source.getOthers() != null) {
                builder.others(new HashMap<>(source.getOthers()));
            }
        }
        builder.dataPermission(dataPermission);
        return builder.build();
    }

    private void restoreStrategy(IgnoreStrategy previous) {
        if (previous == null) {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        } else {
            InterceptorIgnoreHelper.handle(previous);
        }
    }

    private enum Decision {
        IGNORE,
        ENFORCE,
        DEFAULT
    }
}
