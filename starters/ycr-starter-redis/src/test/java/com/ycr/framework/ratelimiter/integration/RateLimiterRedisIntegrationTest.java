package com.ycr.framework.ratelimiter.integration;

import com.ycr.framework.cache.util.RedisUtils;
import com.ycr.framework.ratelimiter.annotation.RateLimiter;
import com.ycr.framework.ratelimiter.aop.RateLimiterAspect;
import com.ycr.framework.ratelimiter.enums.LimitType;
import com.ycr.framework.ratelimiter.exception.RateLimiterException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.api.RedissonClient;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 限流真实 Redis 7.4 + Boot Redisson V4 自动装配与真实 Spring 代理集成测试。
 *
 * @author ycr
 */
@EnabledIfEnvironmentVariable(named = "YCR_REDIS_INTEGRATION_TESTS", matches = "true")
class RateLimiterRedisIntegrationTest {

    private static final String TRUSTED_PROXY_IP = "10.20.0.1";

    private static ConfigurableApplicationContext applicationContext;
    private static RedissonClient redissonClient;
    private static RateLimitedProbeService probeService;
    private static String keyPrefix;

    @BeforeAll
    static void startApplication() {
        keyPrefix = "ycr:test:ratelimiter:" + UUID.randomUUID();
        Map<String, Object> props = buildRedisBootProperties();
        props.put("spring.main.register-shutdown-hook", "false");
        props.put("spring.jmx.enabled", "false");
        props.put("ycr.ratelimiter.key-prefix", keyPrefix);
        props.put("ycr.ratelimiter.trusted-proxies[0]", TRUSTED_PROXY_IP);

        applicationContext = new SpringApplicationBuilder(RateLimiterIntegrationApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .properties(props)
                .run();
        redissonClient = applicationContext.getBean(RedissonClient.class);
        probeService = applicationContext.getBean(RateLimitedProbeService.class);
    }

    @AfterAll
    static void stopApplication() {
        try {
            if (redissonClient != null && !redissonClient.isShutdown() && keyPrefix != null) {
                redissonClient.getKeys().deleteByPattern(keyPrefix + ":*");
                redissonClient.getKeys().deleteByPattern("{" + keyPrefix + ":*");
            }
        } finally {
            RequestContextHolder.resetRequestAttributes();
            if (applicationContext != null) {
                applicationContext.close();
            }
        }
    }

    @Test
    @DisplayName("真实Boot自动装配与Spring代理下超限请求应被Redis限流拒绝")
    void shouldRejectExcessRequestsThroughRealSpringProxyAndAutoConfiguration() {
        assertThat(AopUtils.isAopProxy(probeService)).isTrue();
        assertThat(applicationContext.getBeansOfType(RateLimiterAspect.class)).hasSize(1);
        assertThat(RedisUtils.getClient()).isSameAs(redissonClient);

        String bizA = "order-" + UUID.randomUUID();
        String bizB = "order-" + UUID.randomUUID();

        assertThat(probeService.limitedByBiz(bizA)).isEqualTo("ok:" + bizA);
        assertThat(probeService.limitedByBiz(bizA)).isEqualTo("ok:" + bizA);
        assertThatThrownBy(() -> probeService.limitedByBiz(bizA))
                .isInstanceOf(RateLimiterException.class)
                .hasMessage("触发限流保护")
                .satisfies(ex -> {
                    RateLimiterException rateEx = (RateLimiterException) ex;
                    assertThat(rateEx.getCode()).isEqualTo(RateLimiterException.CODE);
                    assertThat(rateEx.getHttpStatus()).isEqualTo(RateLimiterException.HTTP_STATUS);
                });

        // 不同 SpEL 键应独立计数，不受已触发限流的业务键影响
        assertThat(probeService.limitedByBiz(bizB)).isEqualTo("ok:" + bizB);
    }

    @Test
    @DisplayName("短窗口键应按60秒兜底且长窗口键应按两倍窗口动态设置TTL")
    void shouldApplyFloorAndDynamicTtlInRealRedis() throws InterruptedException {
        String shortBiz = "short-" + UUID.randomUUID();
        String longBiz = "long-" + UUID.randomUUID();

        assertThat(probeService.shortWindow(shortBiz)).isEqualTo("short:" + shortBiz);
        assertThat(probeService.longWindow(longBiz)).isEqualTo("long:" + longBiz);

        String shortKey = keyPrefix + ":ttl-short:v2:2:SECONDS:" + shortBiz;
        String longKey = keyPrefix + ":ttl-long:v2:45:SECONDS:" + longBiz;

        long shortTtlMs = redissonClient.getRateLimiter(shortKey).remainTimeToLive();
        long longTtlMs = redissonClient.getRateLimiter(longKey).remainTimeToLive();

        // 短窗口 2s * 2 = 4s 小于最小兜底 60s，应按 60s 过期
        assertThat(shortTtlMs).isBetween(40_000L, 60_000L);
        // 长窗口 45s * 2 = 90s 大于最小兜底 60s，应按动态两倍窗口过期
        assertThat(longTtlMs).isBetween(70_000L, 90_000L);
        assertThat(longTtlMs).isGreaterThan(shortTtlMs);

        // 缩短本次测试的等待时间，保持同一 JVM 与代理，验证过期后能重新取到配额。
        var limiter = redissonClient.getRateLimiter(shortKey);
        limiter.expire(java.time.Duration.ofMillis(50));
        for (int i = 0; i < 100 && limiter.isExists(); i++) {
            Thread.sleep(10);
        }
        assertThat(limiter.isExists()).isFalse();
        assertThat(probeService.shortWindow(shortBiz)).isEqualTo("short:" + shortBiz);
        assertThat(limiter.remainTimeToLive()).isPositive();
    }

    @Test
    @DisplayName("IP限流应仅对可信反代采信XFF并拒绝不可信客户端伪造头绕过")
    void shouldEnforceTrustedProxyBoundaryForIpRateLimiting() {
        String untrustedClient = "198.51.100.20";
        String spoofedIpA = "203.0.113.1";
        String spoofedIpB = "203.0.113.2";

        // 不可信来源即使伪造不同 X-Forwarded-For，仍应按 remoteAddr 共用限流桶并拒绝第二次请求
        assertThat(withRequest(untrustedClient, spoofedIpA, probeService::limitedByIp)).isEqualTo("ip-ok");
        assertThatThrownBy(() -> withRequest(untrustedClient, spoofedIpB, probeService::limitedByIp))
                .isInstanceOf(RateLimiterException.class)
                .satisfies(ex -> assertThat(((RateLimiterException) ex).getCode()).isEqualTo("429"));
        assertThat(redissonClient.getRateLimiter(ipKey(untrustedClient)).isExists()).isTrue();
        assertThat(redissonClient.getRateLimiter(ipKey(spoofedIpA)).isExists()).isFalse();
        assertThat(redissonClient.getRateLimiter(ipKey(spoofedIpB)).isExists()).isFalse();

        // 可信反代来源应提取 X-Forwarded-For 首个客户端 IP，按真实客户端隔离限流
        String realClientA = "203.0.113.10";
        String realClientB = "203.0.113.11";
        assertThat(withRequest(TRUSTED_PROXY_IP, realClientA + ", " + TRUSTED_PROXY_IP, probeService::limitedByIp))
                .isEqualTo("ip-ok");
        assertThatThrownBy(() -> withRequest(
                TRUSTED_PROXY_IP, realClientA + ", 10.20.0.99", probeService::limitedByIp))
                .isInstanceOf(RateLimiterException.class);
        assertThat(withRequest(TRUSTED_PROXY_IP, realClientB + ", " + TRUSTED_PROXY_IP, probeService::limitedByIp))
                .isEqualTo("ip-ok");

        // 可信反代缺失或空白 X-Forwarded-For 时应回退到代理 remoteAddr
        assertThat(withRequest(TRUSTED_PROXY_IP, null, probeService::limitedByIp)).isEqualTo("ip-ok");
        assertThatThrownBy(() -> withRequest(TRUSTED_PROXY_IP, "   ", probeService::limitedByIp))
                .isInstanceOf(RateLimiterException.class);
        assertThat(redissonClient.getRateLimiter(ipKey(TRUSTED_PROXY_IP)).isExists()).isTrue();
    }

    private static String ipKey(String ip) {
        return keyPrefix + ":ip-boundary:v1:10:SECONDS:" + ip;
    }

    private static <T> T withRequest(String remoteAddr, String forwardedFor, Supplier<T> action) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            return action.get();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private static Map<String, Object> buildRedisBootProperties() {
        String address = requiredEnvironmentVariable("YCR_TEST_REDIS_ADDRESS").trim();
        URI uri = URI.create(address);
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalStateException("YCR_TEST_REDIS_ADDRESS must include a valid host: " + address);
        }
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("spring.data.redis.host", uri.getHost());
        props.put("spring.data.redis.port", uri.getPort() > 0 ? uri.getPort() : 6379);
        if ("rediss".equalsIgnoreCase(uri.getScheme())) {
            props.put("spring.data.redis.ssl.enabled", "true");
        }
        String path = uri.getPath();
        if (path != null && path.length() > 1) {
            props.put("spring.data.redis.database", path.substring(1));
        }
        String password = System.getenv("YCR_TEST_REDIS_PASSWORD");
        if (password != null && !password.isBlank()) {
            props.put("spring.data.redis.password", password);
        } else if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            int colon = uri.getUserInfo().indexOf(':');
            if (colon >= 0) {
                String user = uri.getUserInfo().substring(0, colon);
                String pass = uri.getUserInfo().substring(colon + 1);
                if (!user.isBlank()) {
                    props.put("spring.data.redis.username", user);
                }
                if (!pass.isBlank()) {
                    props.put("spring.data.redis.password", pass);
                }
            } else {
                props.put("spring.data.redis.password", uri.getUserInfo());
            }
        }
        return props;
    }

    private static String requiredEnvironmentVariable(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " must be configured when Redis integration tests are enabled");
        }
        return value;
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class RateLimiterIntegrationApplication {

        @Bean
        RateLimitedProbeService rateLimitedProbeService() {
            return new RateLimitedProbeService();
        }
    }

    /** 供真实 Spring AOP 代理织入的限流探针服务。 */
    public static class RateLimitedProbeService {

        @RateLimiter(name = "biz-limit", key = "#bizId", rate = 2, interval = 5,
                unit = TimeUnit.SECONDS, message = "触发限流保护")
        public String limitedByBiz(String bizId) {
            return "ok:" + bizId;
        }

        @RateLimiter(name = "ttl-short", key = "#bizId", rate = 2, interval = 2, unit = TimeUnit.SECONDS)
        public String shortWindow(String bizId) {
            return "short:" + bizId;
        }

        @RateLimiter(name = "ttl-long", key = "#bizId", rate = 2, interval = 45, unit = TimeUnit.SECONDS)
        public String longWindow(String bizId) {
            return "long:" + bizId;
        }

        @RateLimiter(name = "ip-boundary", type = LimitType.IP, rate = 1, interval = 10, unit = TimeUnit.SECONDS)
        public String limitedByIp() {
            return "ip-ok";
        }
    }
}
