package com.ycr.framework.idempotent.aop;

import cn.hutool.core.text.CharSequenceUtil;
import com.ycr.framework.context.constant.YcrAspectOrder;
import com.ycr.framework.idempotent.annotation.Idempotent;
import com.ycr.framework.idempotent.autoconfigure.IdempotentProperties;
import com.ycr.framework.idempotent.exception.IdempotentException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.redisson.api.RBucket;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

/**
 * 幂等切面 —— 基于 Redisson SETNX（{@code RBucket.trySet}）
 *
 * <p>键解析优先级：显式 SpEL {@code @Idempotent.key} → 请求头 {@code Idempotency-Key}
 * → 请求上下文/入参摘要（SHA-256）；匿名且无入参无请求头时拒绝执行防止全局误撞。</p>
 *
 * @author ycr
 */
@Slf4j
@Aspect
@Order(YcrAspectOrder.IDEMPOTENT)
public class IdempotentAspect {

    private final IdempotentProperties properties;
    private final RedissonClient redissonClient;
    private final MeterRegistry meterRegistry;
    private final SpelExpressionParser parser = new SpelExpressionParser();
    private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();

    public IdempotentAspect(IdempotentProperties properties, RedissonClient redissonClient) {
        this(properties, redissonClient, null);
    }

    public IdempotentAspect(IdempotentProperties properties,
                            RedissonClient redissonClient,
                            MeterRegistry meterRegistry) {
        this.properties = properties;
        this.redissonClient = redissonClient;
        this.meterRegistry = meterRegistry;
    }

    @Around("@annotation(idempotent)")
    public Object around(ProceedingJoinPoint joinPoint, Idempotent idempotent) throws Throwable {
        String key = resolveKey(joinPoint, idempotent);
        RBucket<String> bucket = redissonClient.getBucket(key);
        String ownerToken = UUID.randomUUID().toString();

        if (!bucket.trySet(ownerToken, idempotent.timeout(), idempotent.unit())) {
            if (meterRegistry != null) {
                meterRegistry.counter("ycr.idempotent.rejected").increment();
            }
            throw new IdempotentException(idempotent.message());
        }

        try {
            return joinPoint.proceed();
        } catch (Throwable e) {
            bucket.compareAndSet(ownerToken, null);
            throw e;
        }
    }

    private String resolveKey(ProceedingJoinPoint joinPoint, Idempotent idempotent) {
        if (idempotent.timeout() <= 0) {
            throw new IllegalStateException("@Idempotent.timeout 必须大于 0");
        }
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();

        String name = CharSequenceUtil.isNotBlank(idempotent.name())
                ? idempotent.name()
                : method.getDeclaringClass().getName() + "#" + method.getName();

        String suffix;
        if (CharSequenceUtil.isNotBlank(idempotent.key())) {
            suffix = evaluateSpel(idempotent.key(), joinPoint, method);
            if (CharSequenceUtil.isBlank(suffix)) {
                throw new IllegalStateException("@Idempotent.key 求值结果不能为空");
            }
        } else {
            suffix = resolveDefaultKeySuffix(joinPoint);
        }

        return properties.getKeyPrefix() + ":" + name + ":" + suffix;
    }

    private String resolveDefaultKeySuffix(ProceedingJoinPoint joinPoint) {
        HttpServletRequest request = currentRequest();
        if (request != null && CharSequenceUtil.isNotBlank(properties.getIdempotencyHeader())) {
            String headerKey = request.getHeader(properties.getIdempotencyHeader());
            if (CharSequenceUtil.isNotBlank(headerKey)) {
                return "hdr:" + headerKey.trim();
            }
        }

        Object[] args = joinPoint.getArgs();
        boolean hasArgs = args != null && args.length > 0;
        String principal = currentPrincipal();
        if (!hasArgs && principal == null) {
            throw new IllegalStateException("@Idempotent.key 必须显式配置，避免同一方法的不同请求共用全局键");
        }

        StringBuilder raw = new StringBuilder();
        if (principal != null) {
            raw.append("u=").append(principal).append('|');
        }
        if (request != null) {
            raw.append(request.getMethod()).append(':').append(request.getRequestURI()).append('|');
        }
        if (hasArgs) {
            raw.append(Arrays.deepToString(args));
        }
        return "fp:" + sha256(raw.toString());
    }

    private HttpServletRequest currentRequest() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                return attrs.getRequest();
            }
        } catch (NoClassDefFoundError ignored) {
            // 非 Web 环境忽略
        }
        return null;
    }

    private String currentPrincipal() {
        try {
            Long userId = com.ycr.framework.context.holder.UserContextHolder.getUserId();
            return userId == null ? null : String.valueOf(userId);
        } catch (NoClassDefFoundError ignored) {
            return null;
        }
    }

    private String evaluateSpel(String expression, ProceedingJoinPoint joinPoint, Method method) {
        EvaluationContext context = new MethodBasedEvaluationContext(
                joinPoint.getTarget(), method, joinPoint.getArgs(), parameterNameDiscoverer);
        Object value = parser.parseExpression(expression).getValue(context);
        return value == null ? "" : value.toString();
    }

    private String sha256(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
