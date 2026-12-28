package com.ycr.framework.cache.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class RedisUtilsTest {

    @AfterEach
    void resetClient() {
        RedisUtils.setRedissonClient(null);
    }

    @Test
    @DisplayName("工具类不可实例化")
    void shouldMatchExpectedBehavior001() throws Exception {
        var constructor = RedisUtils.class.getDeclaredConstructor();
        constructor.setAccessible(true);

        assertThrows(Exception.class, constructor::newInstance);
    }

    @Test
    @DisplayName("buildKey_应正确拼接前缀和键")
    void shouldMatchExpectedBehavior002() {
        assertEquals("user:1001", RedisUtils.buildKey("user", "1001"));
    }

    @Test
    @DisplayName("buildKey_多段拼接")
    void shouldMatchExpectedBehavior003() {
        assertEquals("app:user:profile:1001", RedisUtils.buildKey("app", "user", "profile", "1001"));
    }

    @Test
    @DisplayName("客户端绑定与解绑应对其他线程立即可见")
    void shouldPropagateBoundClientAcrossThreads() throws Exception {
        RedissonClient client = mock(RedissonClient.class);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Runnable unbind = RedisUtils.bindRedissonClient(client);
            Future<RedissonClient> seen = executor.submit(RedisUtils::getClient);
            assertSame(client, seen.get(5, TimeUnit.SECONDS));

            unbind.run();

            Future<IllegalStateException> afterUnbind = executor.submit(
                    () -> assertThrows(IllegalStateException.class, RedisUtils::getClient));
            assertEquals("RedissonClient 尚未初始化，请检查是否引入了 Redisson 依赖",
                    afterUnbind.get(5, TimeUnit.SECONDS).getMessage());
            verify(client, never()).shutdown();
            verify(client, never()).shutdown(anyLong(), anyLong(), any(TimeUnit.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("按绑定句柄解绑仅清理自身且绝不代关客户端")
    void shouldOnlyUnbindMatchingBindingWithoutShuttingDownClient() {
        RedissonClient first = mock(RedissonClient.class);
        RedissonClient second = mock(RedissonClient.class);

        Runnable unbindFirst = RedisUtils.bindRedissonClient(first);
        Runnable unbindSecond = RedisUtils.bindRedissonClient(second);

        // 旧绑定解绑不得误清后续绑定
        unbindFirst.run();
        assertSame(second, RedisUtils.getClient());

        unbindSecond.run();
        assertThrows(IllegalStateException.class, RedisUtils::getClient);

        verify(first, never()).shutdown();
        verify(first, never()).shutdown(anyLong(), anyLong(), any(TimeUnit.class));
        verify(second, never()).shutdown();
        verify(second, never()).shutdown(anyLong(), anyLong(), any(TimeUnit.class));
    }

    @Test
    @DisplayName("同一客户端实例跨两次绑定时先解绑旧句柄不得误清最新绑定")
    void shouldNotClearNewerBindingEvenForSameClientInstance() {
        RedissonClient shared = mock(RedissonClient.class);

        Runnable firstBinding = RedisUtils.bindRedissonClient(shared);
        Runnable secondBinding = RedisUtils.bindRedissonClient(shared);

        firstBinding.run();
        assertSame(shared, RedisUtils.getClient());

        secondBinding.run();
        assertThrows(IllegalStateException.class, RedisUtils::getClient);
        verify(shared, never()).shutdown();
    }

}
