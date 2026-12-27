package com.ycr.framework.data.permission.scope;

import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.holder.AuthorizedOperationContextHolder.ActiveFrame;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.data.permission.exception.DataPermissionException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 按调用帧管理的数据权限范围上下文（V1.1.1 §6.1 / §6.3 + B1 / B2-2 契约）。
 *
 * <p>核心不变量：</p>
 * <ul>
 *     <li><b>零跨调用帧共享缓存（B1）</b>：每次受治理访问均按当前活动调用栈向可信 {@link DataScopeResolver} 实时解析，
 *         绝不在线程级缓存历史 {@link DataScope}；</li>
 *     <li><b>严格区分可信授权依据与普通附加收窄范围（B2-2）</b>：
 *         <ul>
 *             <li>{@link #push(DataScope)} / {@link #pop()} / {@link #runWithScope(DataScope, Supplier)}
 *                 是面向业务代码的<b>普通附加收窄接口</b>，仅能在已有可信授权范围基础上按 AND 进一步收窄，
 *                 绝不能凭空建立授权、不能替代 {@link DataScopeResolver}、也不能解除歧义帧或放宽权限；</li>
 *             <li>唯一明确授权帧由 {@link DataScopeResolver#resolve(AuthorizedOperationContext)} 提供可信有效范围；</li>
 *             <li>歧义授权帧（{@code @RequireAnyPermission} / 多权限码叠加）仅通过
 *                 {@link DataScopeResolver#resolveAmbiguous(AuthorizedOperationContext, String)} 获取可信有效范围，
 *                 若通过 {@link #runWithOperationBasis(String, Supplier)} 声明候选权限码，框架先校验其绑定到当前帧
 *                 {@code frameId} 且存在于 {@link AuthorizedOperationContext#grantedPermissions()} 中，未授权权限码立即拒绝；</li>
 *             <li>无 {@code @Require*} 授权帧的合法后台/定时任务入口必须通过
 *                 {@link #runWithTaskAuthority(String, Supplier)} 声明任务授权标识并由
 *                 {@link DataScopeResolver#resolveTaskScope(String)} 返回非空可信范围，否则一律 fail-closed 拒绝。</li>
 *         </ul>
 *     </li>
 * </ul>
 *
 * @author ycr
 */
public final class DataScopeContext {

    private static final ThreadLocal<Deque<ExplicitFrame>> EXPLICIT_FRAMES = new ThreadLocal<>();
    private static final ThreadLocal<Deque<OperationBasisFrame>> OPERATION_BASIS_FRAMES = new ThreadLocal<>();
    private static final ThreadLocal<Deque<String>> TASK_AUTHORITY_FRAMES = new ThreadLocal<>();
    private static final ThreadLocal<Integer> ENFORCED_DEPTH = new ThreadLocal<>();

    private DataScopeContext() {
    }

    /**
     * 兼容单帧入口：获取当前最内层有效数据范围（不跨帧缓存）。
     */
    public static DataScope get(DataScopeResolver resolver) {
        List<DataScope> scopes = resolveActiveScopes(resolver);
        return scopes.get(scopes.size() - 1);
    }

    /**
     * 按外层到内层顺序解析当前线程全部活动调用帧的可信有效数据范围及附加收窄范围，供 SQL 处理器逐层取交集（AND）。
     */
    public static List<DataScope> resolveActiveScopes(DataScopeResolver resolver) {
        List<ActiveFrame> authFrames = AuthorizedOperationContextHolder.activeFrames();
        Deque<ExplicitFrame> explicitDeque = EXPLICIT_FRAMES.get();
        Deque<OperationBasisFrame> basisDeque = OPERATION_BASIS_FRAMES.get();
        Deque<String> taskDeque = TASK_AUTHORITY_FRAMES.get();
        boolean hasTaskAuthority = taskDeque != null && !taskDeque.isEmpty();

        // 无任何活动授权帧且无受信任任务授权依据 -> 即使存在手工 runWithScope(ALL/SELF) 也必须 fail-closed 拒绝
        if (authFrames.isEmpty() && !hasTaskAuthority) {
            throw new DataPermissionException(
                    "当前缺少可信授权操作依据或任务授权依据；普通显式 DataScope 仅能收窄已有授权，拒绝受治理数据访问");
        }

        Map<Long, List<DataScope>> explicitByFrameId = groupExplicitByFrameId(explicitDeque);
        List<DataScope> scopes = new ArrayList<>();

        // 1. 合法任务入口的可信授权范围（无 @Require* 时作为根授权依据；存在内层授权帧时仍保留作为外层约束）
        if (hasTaskAuthority) {
            for (String taskKey : taskDeque) {
                scopes.add(invokeTaskResolver(resolver, taskKey));
            }
        }

        // 2. 根级普通附加收窄范围（仅在已具备根任务依据或后续活动授权帧时叠加收窄，绝不单独构成授权依据）
        List<DataScope> rootExplicit = explicitByFrameId.get(AuthorizedOperationContextHolder.NO_ACTIVE_FRAME_ID);
        if (rootExplicit != null) {
            scopes.addAll(rootExplicit);
        }

        // 3. 逐帧校验并解析全部活动授权帧（外层 → 内层），同权限码嵌套不合并帧
        for (ActiveFrame activeFrame : authFrames) {
            AuthorizedOperationContext operation = activeFrame.context();
            long frameId = activeFrame.frameId();
            String boundBasis = basisForFrame(basisDeque, frameId);
            List<DataScope> boundExplicit = explicitByFrameId.get(frameId);

            if (operation.ambiguous()) {
                // 声明了候选权限码时，框架先强校验该权限码确实在本帧通过了 PermissionChecker 鉴权
                if (boundBasis != null && !operation.hasGrantedPermission(boundBasis)) {
                    throw new DataPermissionException(
                            "声明的数据范围授权依据权限码 [" + boundBasis + "] 未在当前调用帧获得权限校验通过，拒绝受治理数据访问");
                }
                // 歧义帧必须由可信 DataScopeResolver.resolveAmbiguous 返回有效范围，绝不接受手工 runWithScope 替代授权
                DataScope trustedAmbiguousScope = invokeAmbiguousResolver(resolver, operation, boundBasis);
                scopes.add(trustedAmbiguousScope);
                if (boundExplicit != null && !boundExplicit.isEmpty()) {
                    // 普通显式范围仅在可信范围之上按 AND 收窄
                    scopes.addAll(boundExplicit);
                }
            } else {
                if (boundBasis != null && !boundBasis.equals(operation.permissionCode())) {
                    throw new DataPermissionException(
                            "当前唯一授权帧权限码 [" + operation.permissionCode()
                                    + "] 与声明依据 [" + boundBasis + "] 不一致，拒绝受治理数据访问");
                }
                scopes.add(invokeUniqueResolver(resolver, operation));
                if (boundExplicit != null && !boundExplicit.isEmpty()) {
                    // 普通显式范围仅在可信范围之上按 AND 收窄，绝不替代或放宽原操作范围
                    scopes.addAll(boundExplicit);
                }
            }
        }

        if (scopes.isEmpty()) {
            throw new DataPermissionException("当前缺少有效数据权限范围依据，拒绝受治理数据访问");
        }
        return List.copyOf(scopes);
    }

    /**
     * 面向业务代码的普通显式<b>附加收窄</b>接口：压入一层收窄范围，绑定到当前活动授权帧 {@code frameId}。
     *
     * <p>本接口仅用于在已有可信授权范围基础上按 AND 进一步限制可见记录，绝不能凭空建立授权或替代可信
     * {@link DataScopeResolver}；必须在 try/finally 中与 {@link #pop()} 配对。</p>
     */
    public static void push(DataScope scope) {
        Objects.requireNonNull(scope, "scope must not be null");
        long currentFrameId = AuthorizedOperationContextHolder.currentFrameId();
        Deque<ExplicitFrame> deque = EXPLICIT_FRAMES.get();
        if (deque == null) {
            deque = new ArrayDeque<>();
            EXPLICIT_FRAMES.set(deque);
        }
        deque.addLast(new ExplicitFrame(currentFrameId, scope));
    }

    /**
     * 弹出最内层普通附加收窄范围。
     */
    public static void pop() {
        Deque<ExplicitFrame> deque = EXPLICIT_FRAMES.get();
        if (deque == null) {
            return;
        }
        deque.pollLast();
        if (deque.isEmpty()) {
            EXPLICIT_FRAMES.remove();
        }
    }

    /**
     * 在普通附加收窄范围帧内执行业务逻辑（仅按 AND 收窄已有可信授权，绝不能凭空建立授权或放宽范围），
     * 无论正常还是异常退出均保证弹出恢复。
     */
    public static <T> T runWithScope(DataScope scope, Supplier<T> supplier) {
        push(scope);
        try {
            return supplier.get();
        } finally {
            pop();
        }
    }

    /**
     * 为当前活动歧义授权帧（如 {@code @RequireAnyPermission}）显式声明本帧适用的已授权操作权限码，
     * 供框架校验已授权状态并交由可信 {@link DataScopeResolver#resolveAmbiguous} 解析有效范围。
     *
     * <p>同一帧的依据在回调结束前不可切换；重复声明相同依据时复用外层绑定。
     * 本接口不创建新的授权帧，也不会跳过鉴权；若当前无活动授权帧或声明权限码未在本帧通过
     * {@code PermissionChecker} 鉴权，访问受治理表时将直接抛出 {@link DataPermissionException}。</p>
     */
    public static <T> T runWithOperationBasis(String permissionCode, Supplier<T> supplier) {
        if (permissionCode == null || permissionCode.isBlank()) {
            throw new DataPermissionException("授权操作依据权限码不能为空");
        }
        long currentFrameId = AuthorizedOperationContextHolder.currentFrameId();
        if (currentFrameId == AuthorizedOperationContextHolder.NO_ACTIVE_FRAME_ID) {
            throw new DataPermissionException("当前不存在已通过鉴权的活动授权帧，禁止声明操作依据权限码");
        }
        Deque<OperationBasisFrame> deque = OPERATION_BASIS_FRAMES.get();
        String basis = permissionCode.trim();
        String activeBasis = basisForFrame(deque, currentFrameId);
        if (activeBasis != null) {
            if (!activeBasis.equals(basis)) {
                throw new DataPermissionException("同一授权帧内不能切换已声明的操作依据");
            }
            return supplier.get();
        }
        if (deque == null) {
            deque = new ArrayDeque<>();
            OPERATION_BASIS_FRAMES.set(deque);
        }
        deque.addLast(new OperationBasisFrame(currentFrameId, basis));
        try {
            return supplier.get();
        } finally {
            deque.pollLast();
            if (deque.isEmpty()) {
                OPERATION_BASIS_FRAMES.remove();
            }
        }
    }

    /**
     * 为合法后台/定时任务入口声明受信任任务授权标识，由可信 {@link DataScopeResolver#resolveTaskScope(String)}
     * 校验并计算有效范围。未在可信策略中授权的任务标识将被 fail-closed 拒绝。
     */
    public static <T> T runWithTaskAuthority(String taskAuthorityKey, Supplier<T> supplier) {
        if (taskAuthorityKey == null || taskAuthorityKey.isBlank()) {
            throw new DataPermissionException("任务授权标识不能为空");
        }
        Deque<String> deque = TASK_AUTHORITY_FRAMES.get();
        if (deque == null) {
            deque = new ArrayDeque<>();
            TASK_AUTHORITY_FRAMES.set(deque);
        }
        deque.addLast(taskAuthorityKey.trim());
        try {
            return supplier.get();
        } finally {
            deque.pollLast();
            if (deque.isEmpty()) {
                TASK_AUTHORITY_FRAMES.remove();
            }
        }
    }

    public static boolean hasExplicitFrames() {
        Deque<ExplicitFrame> deque = EXPLICIT_FRAMES.get();
        return deque != null && !deque.isEmpty();
    }

    public static boolean hasTaskAuthorities() {
        Deque<String> deque = TASK_AUTHORITY_FRAMES.get();
        return deque != null && !deque.isEmpty();
    }

    public static void enterEnforced() {
        Integer depth = ENFORCED_DEPTH.get();
        ENFORCED_DEPTH.set(depth == null ? 1 : depth + 1);
    }

    public static void exitEnforced() {
        Integer depth = ENFORCED_DEPTH.get();
        if (depth == null || depth <= 1) {
            ENFORCED_DEPTH.remove();
        } else {
            ENFORCED_DEPTH.set(depth - 1);
        }
    }

    public static boolean isEnforcedActive() {
        Integer depth = ENFORCED_DEPTH.get();
        return depth != null && depth > 0;
    }

    public static void clear() {
        EXPLICIT_FRAMES.remove();
        OPERATION_BASIS_FRAMES.remove();
        TASK_AUTHORITY_FRAMES.remove();
        ENFORCED_DEPTH.remove();
    }

    static Object capture() {
        Deque<ExplicitFrame> explicit = EXPLICIT_FRAMES.get();
        Deque<OperationBasisFrame> bases = OPERATION_BASIS_FRAMES.get();
        Deque<String> tasks = TASK_AUTHORITY_FRAMES.get();
        Integer enforced = ENFORCED_DEPTH.get();
        boolean emptyExplicit = explicit == null || explicit.isEmpty();
        boolean emptyBases = bases == null || bases.isEmpty();
        boolean emptyTasks = tasks == null || tasks.isEmpty();
        if (emptyExplicit && emptyBases && emptyTasks && (enforced == null || enforced <= 0)) {
            return null;
        }
        return new Snapshot(
                emptyExplicit ? List.of() : List.copyOf(explicit),
                emptyBases ? List.of() : List.copyOf(bases),
                emptyTasks ? List.of() : List.copyOf(tasks),
                enforced == null ? 0 : enforced);
    }

    static void restore(Object captured) {
        if (captured == null) {
            clear();
            return;
        }
        if (captured instanceof DataScope legacyScope) {
            clear();
            push(legacyScope);
            return;
        }
        Snapshot snapshot = (Snapshot) captured;
        clear();
        if (!snapshot.explicitFrames().isEmpty()) {
            EXPLICIT_FRAMES.set(new ArrayDeque<>(snapshot.explicitFrames()));
        }
        if (!snapshot.operationBasisFrames().isEmpty()) {
            OPERATION_BASIS_FRAMES.set(new ArrayDeque<>(snapshot.operationBasisFrames()));
        }
        if (!snapshot.taskAuthorityFrames().isEmpty()) {
            TASK_AUTHORITY_FRAMES.set(new ArrayDeque<>(snapshot.taskAuthorityFrames()));
        }
        if (snapshot.enforcedDepth() > 0) {
            ENFORCED_DEPTH.set(snapshot.enforcedDepth());
        }
    }

    private static Map<Long, List<DataScope>> groupExplicitByFrameId(Deque<ExplicitFrame> explicitDeque) {
        if (explicitDeque == null || explicitDeque.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<DataScope>> grouped = new HashMap<>();
        for (ExplicitFrame frame : explicitDeque) {
            grouped.computeIfAbsent(frame.boundAuthFrameId(), k -> new ArrayList<>()).add(frame.scope());
        }
        return grouped;
    }

    private static String basisForFrame(Deque<OperationBasisFrame> bases, long frameId) {
        if (bases != null) {
            for (OperationBasisFrame basis : bases) {
                if (basis.boundAuthFrameId() == frameId) {
                    return basis.permissionCode();
                }
            }
        }
        return null;
    }

    private static DataScope invokeUniqueResolver(DataScopeResolver resolver, AuthorizedOperationContext operation) {
        if (resolver == null) {
            throw new DataPermissionException("缺少 DataScopeResolver，拒绝受治理数据访问");
        }
        DataScope resolved;
        try {
            resolved = resolver.resolve(operation);
        } catch (DataPermissionException e) {
            throw e;
        } catch (Exception e) {
            throw new DataPermissionException("数据权限范围解析失败，已 fail-closed 中止本次查询", e);
        }
        return resolved == null ? DataScope.empty() : resolved;
    }

    private static DataScope invokeAmbiguousResolver(DataScopeResolver resolver,
                                                     AuthorizedOperationContext operation,
                                                     String boundBasis) {
        if (resolver == null) {
            throw new DataPermissionException("缺少 DataScopeResolver，无法解析歧义授权帧，拒绝受治理数据访问");
        }
        DataScope resolved;
        try {
            resolved = resolver.resolveAmbiguous(operation, boundBasis);
        } catch (DataPermissionException e) {
            throw e;
        } catch (Exception e) {
            throw new DataPermissionException("歧义授权帧可信数据范围解析失败，已 fail-closed 中止访问", e);
        }
        if (resolved == null || resolved.isEmpty()) {
            throw new DataPermissionException(
                    "当前歧义授权帧（如 @RequireAnyPermission 或多权限码叠加）缺少可信数据范围授权依据，拒绝受治理数据访问");
        }
        return resolved;
    }

    private static DataScope invokeTaskResolver(DataScopeResolver resolver, String taskAuthorityKey) {
        if (resolver == null) {
            throw new DataPermissionException("缺少 DataScopeResolver，无法验证任务授权依据，拒绝受治理数据访问");
        }
        DataScope resolved;
        try {
            resolved = resolver.resolveTaskScope(taskAuthorityKey);
        } catch (DataPermissionException e) {
            throw e;
        } catch (Exception e) {
            throw new DataPermissionException("后台任务可信数据范围解析失败，已 fail-closed 中止访问", e);
        }
        if (resolved == null || resolved.isEmpty()) {
            throw new DataPermissionException(
                    "任务授权标识 [" + taskAuthorityKey + "] 未获得有效可信数据范围授权，拒绝受治理数据访问");
        }
        return resolved;
    }

    private record ExplicitFrame(long boundAuthFrameId, DataScope scope) {
    }

    private record OperationBasisFrame(long boundAuthFrameId, String permissionCode) {
    }

    private record Snapshot(List<ExplicitFrame> explicitFrames,
                            List<OperationBasisFrame> operationBasisFrames,
                            List<String> taskAuthorityFrames,
                            int enforcedDepth) {
    }
}
