package com.ycr.framework.context.holder;

import com.ycr.framework.context.model.AuthorizedOperationContext;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * 栈式授权操作依据持有者。
 *
 * <p>每次授权通过且存在权限码约束时压栈，退出（含异常退出）时仅弹出当前帧并恢复外层帧；
 * 栈按外层到内层顺序保存，便于后续数据权限对活动帧逐层收窄而不丢失外层约束。</p>
 *
 * @author ycr
 */
public final class AuthorizedOperationContextHolder {

    private static final ThreadLocal<Deque<AuthorizedOperationContext>> HOLDER = new ThreadLocal<>();

    private AuthorizedOperationContextHolder() {
    }

    /**
     * 压入一层授权操作依据。
     */
    public static void push(AuthorizedOperationContext context) {
        if (context == null) {
            return;
        }
        Deque<AuthorizedOperationContext> deque = HOLDER.get();
        if (deque == null) {
            deque = new ArrayDeque<>();
            HOLDER.set(deque);
        }
        deque.addLast(context);
    }

    /**
     * 弹出当前最内层授权操作依据；栈空时自动清理 ThreadLocal。
     */
    public static void pop() {
        Deque<AuthorizedOperationContext> deque = HOLDER.get();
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
        Deque<AuthorizedOperationContext> deque = HOLDER.get();
        return deque == null || deque.isEmpty() ? null : deque.peekLast();
    }

    /**
     * 获取当前线程全部活动授权操作帧的不可变快照（从最外层到最内层）。
     */
    public static List<AuthorizedOperationContext> stack() {
        Deque<AuthorizedOperationContext> deque = HOLDER.get();
        return deque == null || deque.isEmpty() ? List.of() : List.copyOf(deque);
    }

    /**
     * 从快照恢复活动栈（用于异步线程上下文传播）。
     */
    public static void restore(List<AuthorizedOperationContext> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            HOLDER.remove();
            return;
        }
        HOLDER.set(new ArrayDeque<>(snapshot));
    }

    /**
     * 清理当前线程的全部授权操作依据。
     */
    public static void clear() {
        HOLDER.remove();
    }
}
