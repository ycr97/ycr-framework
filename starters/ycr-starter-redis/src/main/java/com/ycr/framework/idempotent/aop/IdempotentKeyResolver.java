package com.ycr.framework.idempotent.aop;

import cn.hutool.core.text.CharSequenceUtil;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.core.exception.BizException;
import com.ycr.framework.idempotent.annotation.Idempotent;
import com.ycr.framework.idempotent.autoconfigure.IdempotentProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.MonthDay;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZonedDateTime;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

/**
 * 幂等键解析器（V1.1.1 第 2.2 节）
 *
 * <p>严格按优先级解析键来源：显式 SpEL {@code @Idempotent.key}（失败或空值禁止回退）
 * → {@code Idempotency-Key} 请求头（限长 128）→ 稳定自动指纹（白名单标量/枚举/明确时间类型/简单 Record）。
 * 全部来源均按 {@code spring.application.name}、可信租户、可信主体与操作隔离，
 * 使用定长前缀规范化编码后做 SHA-256 摘要，杜绝分隔符拼接碰撞、明文泄漏与任意 DTO {@code toString()}。</p>
 *
 * @author ycr
 */
final class IdempotentKeyResolver {

    static final int MAX_IDEMPOTENCY_HEADER_LENGTH = 128;

    private static final Set<Class<?>> SCALARS = Set.of(
            String.class, Boolean.class, Character.class, Byte.class, Short.class, Integer.class, Long.class,
            Float.class, Double.class, BigDecimal.class, BigInteger.class, UUID.class, Instant.class,
            LocalDate.class, LocalTime.class, LocalDateTime.class, OffsetTime.class, OffsetDateTime.class,
            ZonedDateTime.class, Year.class, YearMonth.class, MonthDay.class, Duration.class, Period.class);
    private static final String DEFAULT_KEY_PREFIX = "ycr:idempotent";
    private static final String DEFAULT_APPLICATION_NAME = "default";
    private static final String KEY_SCHEMA_VERSION = "v1";

    private static final Class<?> SERVLET_REQUEST_CLASS = loadOptionalClass("jakarta.servlet.ServletRequest");
    private static final Class<?> SERVLET_RESPONSE_CLASS = loadOptionalClass("jakarta.servlet.ServletResponse");

    private final IdempotentProperties properties;
    private final String applicationName;
    private final SpelExpressionParser parser = new SpelExpressionParser();
    private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();
    IdempotentKeyResolver(IdempotentProperties properties, String applicationName) {
        this.properties = properties;
        this.applicationName = CharSequenceUtil.isNotBlank(applicationName)
                ? applicationName.trim()
                : DEFAULT_APPLICATION_NAME;
    }

    /**
     * 解析最终 Redis 幂等键（不含业务明文）。
     */
    ResolvedKey resolve(ProceedingJoinPoint joinPoint, Method targetMethod, Idempotent idempotent) {
        if (idempotent.timeout() <= 0) {
            throw new IllegalStateException("@Idempotent.timeout 必须大于 0");
        }

        String operationKind;
        String operation;
        if (CharSequenceUtil.isNotBlank(idempotent.name())) {
            operationKind = "name";
            operation = idempotent.name().trim();
        } else {
            operationKind = "method";
            operation = targetMethod.toGenericString();
        }

        String tenant = currentTrustedTenant();
        String principal = currentTrustedPrincipal();

        CanonicalDigest digest = new CanonicalDigest();
        digest.appendField("ver", KEY_SCHEMA_VERSION);
        digest.appendField("app", applicationName);
        digest.appendField("tenant", tenant != null ? tenant : "none");
        digest.appendField("principal", principal != null ? principal : "anon");
        digest.appendField("opKind", operationKind);
        digest.appendField("op", operation);

        String keyPrefix = resolveKeyPrefix();

        // 1. 显式 SpEL 键优先：解析失败、求值异常、空值或不支持类型均不得回退
        if (CharSequenceUtil.isNotBlank(idempotent.key())) {
            digest.appendField("src", "spel");
            Object value = evaluateSpel(idempotent.key(), joinPoint, targetMethod);
            if (value == null || (value instanceof String str && str.isBlank())) {
                throw new IllegalStateException("@Idempotent.key 求值结果不能为空");
            }
            if (!appendValue(digest, value)) {
                throw new IllegalStateException("@Idempotent.key 求值结果不能为空");
            }
            return new ResolvedKey(keyPrefix + ":spel:" + digest.finishHex(), operation, "spel");
        }

        // 2. 请求头 Idempotency-Key 次之：限长 128 且禁止控制字符
        RequestSnapshot request = currentRequestSnapshot(properties.getIdempotencyHeader());
        if (request != null && request.headerValue() != null) {
            String rawHeader = request.headerValue();
            if (rawHeader.length() > MAX_IDEMPOTENCY_HEADER_LENGTH) {
                throw new BizException("400",
                        "请求头 " + properties.getIdempotencyHeader() + " 长度不能超过 " + MAX_IDEMPOTENCY_HEADER_LENGTH);
            }
            if (rawHeader.chars().anyMatch(Character::isISOControl)) {
                throw new BizException("400", "请求头 " + properties.getIdempotencyHeader() + " 包含非法控制字符");
            }
            String trimmed = rawHeader.strip();
            if (!trimmed.isEmpty()) {
                digest.appendField("src", "hdr");
                digest.appendField("hdr", trimmed);
                return new ResolvedKey(keyPrefix + ":hdr:" + digest.finishHex(), operation, "hdr");
            }
        }

        // 3. 稳定自动指纹：仅白名单标量/枚举/明确时间类型/简单 Record，排除 Servlet 请求响应
        digest.appendField("src", "fp");
        digest.appendField("httpMethod", request != null ? request.httpMethod() : null);
        digest.appendField("httpUri", request != null ? request.requestUri() : null);

        Object[] args = joinPoint.getArgs();
        Class<?>[] parameterTypes = targetMethod.getParameterTypes();
        boolean hasDistinguishingArg = false;
        int businessArgIndex = 0;
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                Object arg = args[i];
                Class<?> declaredType = i < parameterTypes.length ? parameterTypes[i] : null;
                if (isExcludedServletArg(declaredType, arg)) {
                    continue;
                }
                digest.appendField("argIndex", Integer.toString(businessArgIndex++));
                if (appendValue(digest, arg)) {
                    hasDistinguishingArg = true;
                }
            }
        }

        if (principal == null && !hasDistinguishingArg) {
            throw new IllegalStateException("@Idempotent.key 必须显式配置，避免同一方法的不同请求共用全局键");
        }

        return new ResolvedKey(keyPrefix + ":fp:" + digest.finishHex(), operation, "fp");
    }

    private Object evaluateSpel(String expressionString, ProceedingJoinPoint joinPoint, Method targetMethod) {
        try {
            var expression = parser.parseExpression(expressionString);
            EvaluationContext context = new MethodBasedEvaluationContext(
                    joinPoint.getTarget(), targetMethod, joinPoint.getArgs(), parameterNameDiscoverer);
            return expression.getValue(context);
        } catch (Exception e) {
            throw new IllegalStateException("@Idempotent.key 求值失败: " + expressionString, e);
        }
    }

    // 仅展开一层简单 Record。禁止递归遍历任意对象图，也不调用业务类型的 toString。
    private boolean appendValue(CanonicalDigest digest, Object value) {
        if (!(value instanceof Record record)) {
            return appendScalar(digest, value);
        }
        digest.appendField("record", record.getClass().getName());
        boolean hasValue = false;
        for (RecordComponent component : record.getClass().getRecordComponents()) {
            Class<?> type = component.getType();
            if (!type.isPrimitive() && !type.isEnum() && !SCALARS.contains(type)) {
                throw unsupported(type);
            }
            try {
                Method accessor = component.getAccessor();
                accessor.trySetAccessible();
                digest.appendField("field", component.getName());
                hasValue |= appendScalar(digest, accessor.invoke(record));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("@Idempotent 无法读取 Record 字段 " + component.getName(), e);
            }
        }
        return hasValue;
    }

    private boolean appendScalar(CanonicalDigest digest, Object value) {
        if (value == null) {
            digest.appendField("null", null);
            return false;
        }
        if (value instanceof Enum<?> item) {
            digest.appendField(item.getDeclaringClass().getName(), item.name());
            return true;
        }
        if (!SCALARS.contains(value.getClass())) {
            throw unsupported(value.getClass());
        }
        String text = value instanceof BigDecimal n ? n.stripTrailingZeros().toString() : value.toString();
        digest.appendField(value.getClass().getName(), text);
        return !text.isBlank();
    }

    private IllegalStateException unsupported(Class<?> type) {
        return new IllegalStateException("@Idempotent 不支持 " + type.getName()
                + "，请显式提供稳定的标量键或 Idempotency-Key");
    }

    private String resolveKeyPrefix() {
        return CharSequenceUtil.isNotBlank(properties.getKeyPrefix())
                ? properties.getKeyPrefix().trim()
                : DEFAULT_KEY_PREFIX;
    }

    private static boolean isExcludedServletArg(Class<?> declaredType, Object arg) {
        if (arg != null) {
            return isServletType(arg.getClass());
        }
        return declaredType != null && isServletType(declaredType);
    }

    private static boolean isServletType(Class<?> type) {
        return (SERVLET_REQUEST_CLASS != null && SERVLET_REQUEST_CLASS.isAssignableFrom(type))
                || (SERVLET_RESPONSE_CLASS != null && SERVLET_RESPONSE_CLASS.isAssignableFrom(type));
    }

    private static String currentTrustedTenant() {
        try {
            return TrustedContextReader.readTenant();
        } catch (NoClassDefFoundError ignored) {
            return null;
        }
    }

    private static String currentTrustedPrincipal() {
        try {
            return TrustedContextReader.readPrincipal();
        } catch (NoClassDefFoundError ignored) {
            return null;
        }
    }

    private static RequestSnapshot currentRequestSnapshot(String headerName) {
        try {
            return ServletRequestReader.read(headerName);
        } catch (NoClassDefFoundError ignored) {
            return null;
        }
    }

    private static Class<?> loadOptionalClass(String className) {
        try {
            return Class.forName(className, false, IdempotentKeyResolver.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    /**
     * 解析完成的幂等键元信息（不含业务明文）。
     */
    record ResolvedKey(String redisKey, String operation, String source) {
    }

    private record RequestSnapshot(String headerValue, String httpMethod, String requestUri) {
    }

    /**
     * 仅从已验证的框架上下文读取可信租户与可信主体，绝不读取裸 HTTP 请求头。
     */
    private static final class TrustedContextReader {

        private TrustedContextReader() {
        }

        private static String readTenant() {
            TenantContext tenant = TenantContextHolder.get();
            if (tenant != null) {
                if (tenant.getTenantId() != null) {
                    return "id:" + tenant.getTenantId();
                }
                if (CharSequenceUtil.isNotBlank(tenant.getTenantCode())) {
                    return "code:" + tenant.getTenantCode().trim();
                }
            }
            UserContext user = UserContextHolder.get();
            if (user != null) {
                if (user.getTenantId() != null) {
                    return "id:" + user.getTenantId();
                }
                if (CharSequenceUtil.isNotBlank(user.getTenantCode())) {
                    return "code:" + user.getTenantCode().trim();
                }
            }
            return null;
        }

        private static String readPrincipal() {
            UserContext user = UserContextHolder.get();
            if (user == null) {
                return null;
            }
            if (user.getUserId() != null) {
                return "uid:" + user.getUserId();
            }
            if (CharSequenceUtil.isNotBlank(user.getUsername())) {
                return "uname:" + user.getUsername().trim();
            }
            if (CharSequenceUtil.isNotBlank(user.getClientId())) {
                return "client:" + user.getClientId().trim();
            }
            return null;
        }
    }

    /**
     * 可选 Servlet 依赖读取器，非 Web 环境不触发类加载失败。
     */
    private static final class ServletRequestReader {

        private ServletRequestReader() {
        }

        private static RequestSnapshot read(String headerName) {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                HttpServletRequest request = attrs.getRequest();
                String headerValue = CharSequenceUtil.isNotBlank(headerName)
                        ? request.getHeader(headerName)
                        : null;
                return new RequestSnapshot(headerValue, request.getMethod(), request.getRequestURI());
            }
            return null;
        }
    }

    /**
     * 基于长度前缀的 SHA-256 规范摘要器，确保任意字符组合不会产生拼接碰撞。
     */
    private static final class CanonicalDigest {

        private final MessageDigest digest;

        private CanonicalDigest() {
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 不可用", e);
            }
        }

        private void appendField(String name, String value) {
            digest.update((byte) 'F');
            updateUtf8(name);
            if (value == null) {
                digest.update((byte) 0);
            } else {
                digest.update((byte) 1);
                updateUtf8(value);
            }
        }

        private void updateUtf8(String text) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            updateInt(bytes.length);
            digest.update(bytes);
        }

        private void updateInt(int value) {
            digest.update((byte) (value >>> 24));
            digest.update((byte) (value >>> 16));
            digest.update((byte) (value >>> 8));
            digest.update((byte) value);
        }

        private String finishHex() {
            return HexFormat.of().formatHex(digest.digest());
        }
    }
}
