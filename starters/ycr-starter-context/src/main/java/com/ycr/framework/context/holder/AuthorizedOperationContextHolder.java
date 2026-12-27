package com.ycr.framework.context.holder;

import com.ycr.framework.context.model.AuthorizedOperationContext;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 栈式授权操作依据持有者。
 *
 * <p>每次授权通过且存在权限码约束时压栈并分配唯一递增 {@code frameId}，退出（含异常退出）时仅弹出当前帧并恢复外层帧；
 * 栈按外层到内层顺序保存，使数据权限层能够：</p>
 * <ul>
 *     <li>区分同一权限码的独立调用帧与嵌套调用帧（不因权限码相同而合并）；</li>
 *     <li>将显式数据范围精确绑定到当前活动授权帧，避免外层显式范围错误消除内层歧义，或内层显式范围反向消除外层歧义。</li>
 * </ul>
 *
 * @author ycr
 */
public final class AuthorizedOperationContextHolder {

    /** 标识当前线程不存在活跃授权操作帧。 */
    public static final long NO_ACTIVE_FRAME_ID = 0L;

    private static final AtomicLong FRAME_SEQUENCE = new AtomicLong(0L);
    private static final ThreadLocal<Deque<Frame>> HOLDER = new ThreadLocal<>();

    private AuthorizedOperationContextHolder() {
    }

    /**
     * 压入一层授权操作依据。
     */
    public static void push(AuthorizedOperationContext context) {
        push(context, null);
    }

    /**
     * 压入一层授权操作依据，并记录触发本次授权的目标方法，便于同连接点内层切面区分外层调用帧与当前方法自身。
     */
    public static void push(AuthorizedOperationContext context, Method invocationMethod) {
        if (context == null) {
            return;
        }
        Deque<Frame> deque = HOLDER.get();
        if (deque == null) {
            deque = new ArrayDeque<>();
            HOLDER.set(deque);
        }
        deque.addLast(new Frame(FRAME_SEQUENCE.incrementAndGet(), context, invocationMethod));
    }

    /**
     * 弹出当前最内层授权操作依据；栈空时自动清理 ThreadLocal。
     */
    public static void pop() {
        Deque<Frame> deque = HOLDER.get();
        if (deque == null) {
            return;
        }
        deque.pollLast();
        if (deque.isEmpty()) {
            HOLDER.remove();
        }
    }

    /**
     * 获取当前最内层（最新生效）的授权操作依据；无活动帧时返回 {@code null}。
     */
    public static AuthorizedOperationContext current() {
        Deque<Frame> deque = HOLDER.get();
        return deque == null || deque.isEmpty() ? null : deque.peekLast().context();
    }

    /**
     * 获取当前最内层活动授权帧的唯一标识；无活动帧时返回 {@link #NO_ACTIVE_FRAME_ID}。
     */
    public static long currentFrameId() {
        Deque<Frame> deque = HOLDER.get();
        return deque == null || deque.isEmpty() ? NO_ACTIVE_FRAME_ID : deque.peekLast().frameId();
    }

    /**
     * 获取当前线程全部活动授权操作帧的不可变快照（从最外层到最内层）。
     */
    public static List<AuthorizedOperationContext> stack() {
        Deque<Frame> deque = HOLDER.get();
        if (deque == null || deque.isEmpty()) {
            return List.of();
        }
        return deque.stream().map(Frame::context).toList();
    }

    /**
     * 获取当前线程全部活动授权帧（含唯一 frameId 与操作依据，从最外层到最内层）。
     */
    public static List<ActiveFrame> activeFrames() {
        Deque<Frame> deque = HOLDER.get();
        if (deque == null || deque.isEmpty()) {
            return List.of();
        }
        List<ActiveFrame> frames = new ArrayList<>(deque.size());
        for (Frame frame : deque) {
            frames.add(new ActiveFrame(frame.frameId(), frame.context()));
        }
        return List.copyOf(frames);
    }

    /**
     * 判断除当前正在执行的 {@code currentMethod} 自身之外，是否已存在来自外层调用的活跃授权操作帧。
     */
    public static boolean hasOuterOperation(Method currentMethod) {
        Deque<Frame> deque = HOLDER.get();
        if (deque == null || deque.isEmpty()) {
            return false;
        }
        if (deque.size() > 1) {
            return true;
        }
        Frame only = deque.peekLast();
        return currentMethod == null || !Objects.equals(only.invocationMethod(), currentMethod);
    }

    /**
     * 捕获含精确 frameId 的活动帧快照（用于异步线程上下文传播，保留显式范围与授权帧的精确绑定）。
     */
    public static Object captureFrames() {
        Deque<Frame> deque = HOLDER.get();
        return deque == null || deque.isEmpty() ? null : List.copyOf(deque);
    }

    /**
     * 从 {@link #captureFrames()} 快照恢复活动帧（保留原 frameId）。
     */
    @SuppressWarnings("unchecked")
    public static void restoreFrames(Object captured) {
        if (captured == null) {
            HOLDER.remove();
            return;
        }
        List<Frame> frames = (List<Frame>) captured;
        if (frames.isEmpty()) {
            HOLDER.remove();
            return;
        }
        HOLDER.set(new ArrayDeque<>(frames));
    }

    /**
     * 从操作依据列表恢复活动栈（兼容入口，分配新 frameId）。
     */
    public static void restore(List<AuthorizedOperationContext> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            HOLDER.remove();
            return;
        }
        Deque<Frame> deque = new ArrayDeque<>(snapshot.size());
        for (AuthorizedOperationContext ctx : snapshot) {
            if (ctx != null) {
                deque.addLast(new Frame(FRAME_SEQUENCE.incrementAndGet(), ctx, null));
            }
        }
        if (deque.isEmpty()) {
            HOLDER.remove();
        } else {
            HOLDER.set(deque);
        }
    }

    /**
     * 清理当前线程的全部授权操作依据。
     */
    public static void clear() {
        HOLDER.remove();
    }

    /**
     * 对外只读活动授权帧视图。
     */
    public record ActiveFrame(long frameId, AuthorizedOperationContext context) {
    }

    private record Frame(long frameId, AuthorizedOperationContext context, Method invocationMethod) {
    }
}
