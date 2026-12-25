package com.ycr.framework.ratelimiter.aop;

import cn.hutool.core.text.CharSequenceUtil;
import com.ycr.framework.context.constant.YcrAspectOrder;
import com.ycr.framework.ratelimiter.annotation.RateLimiter;
import com.ycr.framework.ratelimiter.autoconfigure.RateLimiterProperties;
import com.ycr.framework.ratelimiter.enums.LimitType;
import com.ycr.framework.ratelimiter.exception.RateLimiterException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.annotation.Order;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 限流切面
 *
 * <p>环绕 {@code @RateLimiter} 方法：解析限流键（前缀 + 名称 + 维度后缀 + 可选 SpEL 键），
 * 取 Redisson 令牌桶（首次 {@code trySetRate} 并设置合理 TTL 防高基数键堆积），
 * {@code tryAcquire} 失败抛 {@link RateLimiterException}。</p>
 *
 * @author ycr
 */
@Slf4j
@Aspect
@Order(YcrAspectOrder.RATE_LIMITER)
public class RateLimiterAspect {

    private static final int MAX_LIMITER_CACHE = 1024;
    private static final Duration MIN_KEY_TTL = Duration.ofSeconds(60);

    private final RateLimiterProperties properties;
    private final RedissonClient redissonClient;
    private final MeterRegistry meterRegistry;
    private final Map<String, RRateLimiter> limiterCache = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, RRateLimiter> eldest) {
                    return size() > MAX_LIMITER_CACHE;
                }
            });
    private final SpelExpressionParser parser = new SpelExpressionParser();
    private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();

    public RateLimiterAspect(RateLimiterProperties properties, RedissonClient redissonClient) {
        this(properties, redissonClient, null);
    }

    public RateLimiterAspect(RateLimiterProperties properties,
                             RedissonClient redissonClient,
                             MeterRegistry meterRegistry) {
        this.properties = properties;
        this.redissonClient = redissonClient;
        this.meterRegistry = meterRegistry;
    }

    @Around("@annotation(rateLimiter)")
    public Object around(ProceedingJoinPoint joinPoint, RateLimiter rateLimiter) throws Throwable {
        validateConfiguration(rateLimiter);
        if (isRateLimited(joinPoint, rateLimiter)) {
            if (meterRegistry != null) {
                meterRegistry.counter("ycr.ratelimiter.rejected", "type", rateLimiter.type().name()).increment();
            }
            throw new RateLimiterException(rateLimiter.message());
        }
        return joinPoint.proceed();
    }

    private boolean isRateLimited(ProceedingJoinPoint joinPoint, RateLimiter rateLimiter) {
        try {
            String key = resolveKey(joinPoint, rateLimiter);
            RateType rateType = rateLimiter.type() == LimitType.CLUSTER ? RateType.PER_CLIENT : RateType.OVERALL;
            Duration interval = Duration.ofMillis(rateLimiter.unit().toMillis(rateLimiter.interval()));

            RRateLimiter limiter = limiterCache.get(key);
            if (limiter == null) {
                limiter = redissonClient.getRateLimiter(key);
                limiter.trySetRate(rateType, rateLimiter.rate(), interval);
                Duration ttl = interval.multipliedBy(2);
                limiter.expire(ttl.compareTo(MIN_KEY_TTL) < 0 ? MIN_KEY_TTL : ttl);
                limiterCache.put(key, limiter);
            }

            return !limiter.tryAcquire();
        } catch (RateLimiterException e) {
            throw e;
        } catch (Exception e) {
            throw new RateLimiterException("服务器限流异常，请稍候再试", e);
        }
    }

    private String resolveKey(ProceedingJoinPoint joinPoint, RateLimiter rateLimiter) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();

        String name = CharSequenceUtil.isNotBlank(rateLimiter.name())
                ? rateLimiter.name()
                : method.getDeclaringClass().getName() + "#" + method.getName();

        StringBuilder keyBuilder = new StringBuilder(properties.getKeyPrefix()).append(":").append(name)
                .append(":v").append(rateLimiter.rate())
                .append(":").append(rateLimiter.interval())
                .append(":").append(rateLimiter.unit().name());

        String dimensionSuffix = resolveDimensionSuffix(rateLimiter);
        if (CharSequenceUtil.isNotBlank(dimensionSuffix)) {
            keyBuilder.append(":").append(dimensionSuffix);
        }

        if (CharSequenceUtil.isNotBlank(rateLimiter.key())) {
            String spelValue = evaluateSpel(rateLimiter.key(), joinPoint, method);
            if (CharSequenceUtil.isNotBlank(spelValue)) {
                keyBuilder.append(":").append(spelValue);
            }
        }
        return keyBuilder.toString();
    }

    private String resolveDimensionSuffix(RateLimiter rateLimiter) {
        if (rateLimiter.type() == LimitType.IP) {
            ServletRequestAttributes attributes =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attributes != null) {
                return resolveClientIp(attributes.getRequest());
            }
            return "";
        }
        if (rateLimiter.type() == LimitType.CLUSTER) {
            return redissonClient.getId();
        }
        return "";
    }

    private String resolveClientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        List<String> trustedProxies = properties.getTrustedProxies();
        if (trustedProxies != null && !trustedProxies.isEmpty() && remoteAddr != null
                && trustedProxies.contains(remoteAddr)) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (CharSequenceUtil.isNotBlank(forwarded)) {
                int comma = forwarded.indexOf(',');
                String client = (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
                if (CharSequenceUtil.isNotBlank(client)) {
                    return client;
                }
            }
        }
        return remoteAddr == null ? "" : remoteAddr;
    }

    private String evaluateSpel(String expression, ProceedingJoinPoint joinPoint, Method method) {
        EvaluationContext context = new MethodBasedEvaluationContext(
                joinPoint.getTarget(), method, joinPoint.getArgs(), parameterNameDiscoverer);
        Object value = parser.parseExpression(expression).getValue(context);
        return value == null ? "" : value.toString();
    }

    private void validateConfiguration(RateLimiter rateLimiter) {
        if (rateLimiter.rate() <= 0) {
            throw new IllegalStateException("@RateLimiter.rate 必须大于 0");
        }
        if (rateLimiter.interval() <= 0) {
            throw new IllegalStateException("@RateLimiter.interval 必须大于 0");
        }
    }
}
