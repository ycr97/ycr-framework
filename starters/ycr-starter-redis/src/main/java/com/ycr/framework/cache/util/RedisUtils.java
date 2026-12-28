package com.ycr.framework.cache.util;

import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Redis 操作工具类 - 基于 Redisson
 *
 * <p>通过 {@link AtomicReference} 保证跨线程可见；容器生命周期绑定与解绑仅维护静态引用，
 * 绝不代为关闭底层 {@link RedissonClient}。</p>
 *
 * @author ycr
 */
public final class RedisUtils {

    private static final String KEY_SEPARATOR = ":";

    private static final AtomicReference<ClientBinding> CLIENT_BINDING = new AtomicReference<>();

    private RedisUtils() {
        throw new UnsupportedOperationException("工具类不可实例化");
    }

    /**
     * 手工设置或清空当前静态持有的 {@link RedissonClient}（传入 {@code null} 时清空绑定）。
     */
    public static void setRedissonClient(RedissonClient redissonClient) {
        CLIENT_BINDING.set(redissonClient == null ? null : new ClientBinding(redissonClient));
    }

    /**
     * 绑定当前容器持有的 {@link RedissonClient}，并返回仅解除本次绑定实例的清理动作。
     *
     * <p>返回的解绑动作使用原子比对，避免双容器交错关闭时误清后续容器绑定，且不会关闭客户端。</p>
     */
    public static Runnable bindRedissonClient(RedissonClient redissonClient) {
        java.util.Objects.requireNonNull(redissonClient);
        ClientBinding binding = new ClientBinding(redissonClient);
        CLIENT_BINDING.set(binding);
        return () -> CLIENT_BINDING.compareAndSet(binding, null);
    }

    public static RedissonClient getClient() {
        ClientBinding current = CLIENT_BINDING.get();
        if (current == null) {
            throw new IllegalStateException("RedissonClient 尚未初始化，请检查是否引入了 Redisson 依赖");
        }
        return current.client;
    }

    public static String buildKey(String... parts) {
        return String.join(KEY_SEPARATOR, parts);
    }

    public static <T> void set(String key, T value) {
        RBucket<T> bucket = getClient().getBucket(key);
        bucket.set(value);
    }

    public static <T> void set(String key, T value, Duration duration) {
        RBucket<T> bucket = getClient().getBucket(key);
        bucket.set(value, duration);
    }

    public static <T> T get(String key) {
        RBucket<T> bucket = getClient().getBucket(key);
        return bucket.get();
    }

    /** 原子获取并删除键值，适用于验证码等一次性凭证。 */
    public static <T> T getAndDelete(String key) {
        RBucket<T> bucket = getClient().getBucket(key);
        return bucket.getAndDelete();
    }

    public static boolean delete(String key) {
        return getClient().getBucket(key).delete();
    }

    public static boolean exists(String key) {
        return getClient().getBucket(key).isExists();
    }

    public static boolean expire(String key, Duration duration) {
        return getClient().getBucket(key).expire(duration);
    }

    /** 按对象身份区分每次绑定，支持同实例跨容器独立解绑。 */
    private static final class ClientBinding {

        private final RedissonClient client;

        private ClientBinding(RedissonClient client) {
            this.client = client;
        }
    }
}
