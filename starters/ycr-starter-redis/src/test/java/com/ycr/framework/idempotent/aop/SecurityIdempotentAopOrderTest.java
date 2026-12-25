package com.ycr.framework.idempotent.aop;

import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.idempotent.annotation.Idempotent;
import com.ycr.framework.idempotent.autoconfigure.IdempotentAutoConfiguration;
import com.ycr.framework.ratelimiter.annotation.RateLimiter;
import com.ycr.framework.ratelimiter.autoconfigure.RateLimiterAutoConfiguration;
import com.ycr.framework.security.annotation.RequirePermission;
import com.ycr.framework.security.autoconfigure.SecurityAutoConfiguration;
import com.ycr.framework.security.exception.ForbiddenException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.util.AopTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 真实跨模块切面顺序集成测试：验证真实 RateLimiterAspect(200) → AuthorizeAspect(300) → IdempotentAspect(500)。
 */
class SecurityIdempotentAopOrderTest {

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    @DisplayName("真实切面链在授权拒绝时限流可执行但幂等绝不占位且业务不执行")
    void unauthorizedRequestShouldNotOccupyIdempotentKeyInRealAspectChain() {
        List<String> events = new ArrayList<>();
        RedissonClient redissonClient = mock(RedissonClient.class);
        RRateLimiter rateLimiter = mock(RRateLimiter.class);
        @SuppressWarnings("unchecked")
        RBucket<Object> bucket = mock(RBucket.class);

        when(redissonClient.getRateLimiter(anyString())).thenReturn(rateLimiter);
        when(rateLimiter.trySetRate(any(), anyLong(), any(Duration.class))).thenReturn(true);
        when(rateLimiter.expire(any(Duration.class))).thenReturn(true);
        when(rateLimiter.tryAcquire()).thenAnswer(inv -> {
            events.add("RATE_LIMITER");
            return true;
        });
        when(redissonClient.getBucket(anyString())).thenReturn(bucket);
        when(bucket.trySet(anyString(), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            events.add("IDEMPOTENT");
            return true;
        });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        AopAutoConfiguration.class,
                        SecurityAutoConfiguration.class,
                        RateLimiterAutoConfiguration.class,
                        IdempotentAutoConfiguration.class))
                .withBean(RedissonClient.class, () -> redissonClient)
                .withUserConfiguration(TargetConfig.class)
                .run(context -> {
                    OrderSubmitService service = context.getBean(OrderSubmitService.class);
                    OrderSubmitService rawService = AopTestUtils.getTargetObject(service);

                    // 1. 授权拒绝：经过 RateLimiter(200)，在 AuthorizeAspect(300) 拦截，Idempotent(500) 绝不占位
                    UserContext deniedUser = new UserContext();
                    deniedUser.setUserId(1L);
                    deniedUser.setPermissions(Set.of("order:read"));
                    UserContextHolder.set(deniedUser);

                    assertThatThrownBy(() -> service.submit("req-denied"))
                            .isInstanceOf(ForbiddenException.class);
                    assertThat(events).containsExactly("RATE_LIMITER");
                    assertThat(rawService.executions.get()).isZero();
                    verify(bucket, never()).trySet(anyString(), anyLong(), any(TimeUnit.class));

                    // 2. 授权通过：按 RateLimiter(200) -> Authorize(300) -> Idempotent(500) -> Target 顺序执行
                    events.clear();
                    UserContext allowedUser = new UserContext();
                    allowedUser.setUserId(2L);
                    allowedUser.setPermissions(Set.of("order:submit"));
                    UserContextHolder.set(allowedUser);

                    assertThat(service.submit("req-ok")).isEqualTo("submitted:req-ok");
                    assertThat(events).containsExactly("RATE_LIMITER", "IDEMPOTENT");
                    assertThat(rawService.executions.get()).isEqualTo(1);
                });
    }

    @Configuration
    static class TargetConfig {

        @Bean
        OrderSubmitService orderSubmitService() {
            return new OrderSubmitService();
        }
    }

    static class OrderSubmitService {

        final AtomicInteger executions = new AtomicInteger();

        @RateLimiter(name = "order-submit", rate = 10, interval = 1, unit = TimeUnit.SECONDS)
        @RequirePermission("order:submit")
        @Idempotent(key = "#requestId", timeout = 30, unit = TimeUnit.SECONDS)
        public String submit(String requestId) {
            executions.incrementAndGet();
            return "submitted:" + requestId;
        }
    }
}
