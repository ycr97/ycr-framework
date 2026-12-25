package com.ycr.framework.context.constant;

import org.springframework.core.Ordered;

/**
 * YCR 统一 AOP 切面执行顺序常量（V1.1.1 第 2.3 节）。
 *
 * <p>同一代理、同一连接点从外到内依次执行，退出时反向执行：</p>
 * <ol>
 *     <li>{@code 100} {@link #LOG}：审计日志</li>
 *     <li>{@code 200} {@link #RATE_LIMITER}：请求级限流</li>
 *     <li>{@code 300} {@link #AUTHORIZE}：方法授权与操作依据建立</li>
 *     <li>{@code 400} {@link #DATA_PERMISSION}：数据权限作用域</li>
 *     <li>{@code 500} {@link #IDEMPOTENT}：幂等防重占位</li>
 *     <li>{@code LOWEST_PRECEDENCE} {@link #TRANSACTION}：Spring 声明式事务</li>
 * </ol>
 *
 * @author ycr
 */
public final class YcrAspectOrder {

    public static final int LOG = 100;

    public static final int RATE_LIMITER = 200;

    public static final int AUTHORIZE = 300;

    public static final int DATA_PERMISSION = 400;

    public static final int IDEMPOTENT = 500;

    public static final int TRANSACTION = Ordered.LOWEST_PRECEDENCE;

    private YcrAspectOrder() {
    }
}
