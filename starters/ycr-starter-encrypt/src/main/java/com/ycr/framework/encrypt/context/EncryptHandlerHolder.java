package com.ycr.framework.encrypt.context;

import com.ycr.framework.encrypt.handler.EncryptHandler;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 加解密处理器持有者。
 *
 * <p>通过 {@link AtomicReference} 保证跨线程可见；容器绑定会生成唯一绑定身份，
 * 释放时仅按本次身份原子解绑，避免多容器交错关闭误清后续容器引用。</p>
 *
 * @author ycr
 */
public final class EncryptHandlerHolder {

    private static final AtomicReference<HandlerBinding> HANDLER_BINDING = new AtomicReference<>();

    private EncryptHandlerHolder() {
    }

    /**
     * 设置当前静态持有的 {@link EncryptHandler}。
     */
    public static void set(EncryptHandler handler) {
        if (handler == null) {
            throw new IllegalArgumentException("EncryptHandler must not be null");
        }
        HANDLER_BINDING.set(new HandlerBinding(handler));
    }

    /**
     * 绑定当前容器持有的 {@link EncryptHandler}，并返回仅解除本次绑定身份的清理动作。
     */
    public static Runnable bind(EncryptHandler handler) {
        if (handler == null) {
            throw new IllegalArgumentException("EncryptHandler must not be null");
        }
        HandlerBinding binding = new HandlerBinding(handler);
        HANDLER_BINDING.set(binding);
        return () -> HANDLER_BINDING.compareAndSet(binding, null);
    }

    /**
     * 获取当前静态持有的 {@link EncryptHandler}，未初始化时抛出异常。
     */
    public static EncryptHandler getRequired() {
        HandlerBinding current = HANDLER_BINDING.get();
        if (current == null) {
            throw new IllegalStateException("EncryptHandler has not been initialized");
        }
        return current.handler;
    }

    /**
     * 清空当前静态持有的 {@link EncryptHandler}。
     */
    public static void clear() {
        HANDLER_BINDING.set(null);
    }

    /** 按对象身份区分每次绑定，支持同实例跨容器独立解绑。 */
    private static final class HandlerBinding {

        private final EncryptHandler handler;

        private HandlerBinding(EncryptHandler handler) {
            this.handler = handler;
        }
    }
}
