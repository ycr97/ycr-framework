package com.ycr.framework.encrypt.context;

import com.ycr.framework.encrypt.handler.EncryptHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EncryptHandlerHolderTest {

    @AfterEach
    void tearDown() {
        EncryptHandlerHolder.clear();
    }

    @Test
    @DisplayName("set后getRequired应返回同一个处理器")
    void shouldMatchExpectedBehavior001() {
        EncryptHandler handler = new EncryptHandler() {
            @Override
            public String encrypt(String plainText) {
                return plainText;
            }

            @Override
            public String decrypt(String cipherText) {
                return cipherText;
            }
        };

        EncryptHandlerHolder.set(handler);

        assertSame(handler, EncryptHandlerHolder.getRequired());
    }

    @Test
    @DisplayName("clear后getRequired应抛出异常")
    void shouldMatchExpectedBehavior002() {
        EncryptHandlerHolder.clear();

        assertThrows(IllegalStateException.class, EncryptHandlerHolder::getRequired);
    }

    @Test
    @DisplayName("set不允许空处理器")
    void shouldMatchExpectedBehavior003() {
        assertThrows(IllegalArgumentException.class, () -> EncryptHandlerHolder.set(null));
    }

    @Test
    @DisplayName("bind不允许空处理器")
    void bindShouldRejectNullHandler() {
        assertThrows(IllegalArgumentException.class, () -> EncryptHandlerHolder.bind(null));
    }

    @Test
    @DisplayName("交错绑定与共享同一实例时解绑应仅释放本次绑定引用")
    void bindShouldUnbindOnlyMatchingBindingIdentity() {
        EncryptHandler first = passthroughHandler();
        EncryptHandler second = passthroughHandler();

        Runnable unbindFirst = EncryptHandlerHolder.bind(first);
        Runnable unbindSecond = EncryptHandlerHolder.bind(second);

        // 先释放旧绑定不得误清新绑定
        unbindFirst.run();
        assertSame(second, EncryptHandlerHolder.getRequired());

        // 释放当前绑定后静态引用应清空
        unbindSecond.run();
        assertThrows(IllegalStateException.class, EncryptHandlerHolder::getRequired);

        // 共享同一实例时按绑定身份独立解绑
        EncryptHandler shared = passthroughHandler();
        Runnable unbindSharedFirst = EncryptHandlerHolder.bind(shared);
        Runnable unbindSharedSecond = EncryptHandlerHolder.bind(shared);

        unbindSharedFirst.run();
        assertSame(shared, EncryptHandlerHolder.getRequired());

        unbindSharedSecond.run();
        assertThrows(IllegalStateException.class, EncryptHandlerHolder::getRequired);

        // 重复执行已失效的解绑动作不得误清后续绑定
        EncryptHandlerHolder.set(first);
        unbindSharedSecond.run();
        assertSame(first, EncryptHandlerHolder.getRequired());
    }

    private EncryptHandler passthroughHandler() {
        return new EncryptHandler() {
            @Override
            public String encrypt(String plainText) {
                return plainText;
            }

            @Override
            public String decrypt(String cipherText) {
                return cipherText;
            }
        };
    }
}
