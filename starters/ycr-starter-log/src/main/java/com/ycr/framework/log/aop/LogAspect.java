package com.ycr.framework.log.aop;

import cn.hutool.core.util.StrUtil;
import cn.hutool.http.useragent.UserAgent;
import cn.hutool.http.useragent.UserAgentUtil;
import com.ycr.framework.context.constant.YcrAspectOrder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.log.annotation.Log;
import com.ycr.framework.log.autoconfigure.LogProperties;
import com.ycr.framework.log.enums.Include;
import com.ycr.framework.log.handler.IpRegionResolver;
import com.ycr.framework.log.handler.LogHandler;
import com.ycr.framework.log.model.LogRecord;
import com.ycr.framework.log.util.LogJsonSupport;
import com.ycr.framework.trace.util.TraceUtils;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.annotation.Order;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.ClassUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

/**
 * 操作日志切面
 *
 * <p>环绕 {@code @Log} 标注的方法：执行前同步采集方法/请求/操作人/请求头/UA/IP 归属地（保证异步落库或事务回调落盘不丢上下文），
 * 对敏感参数脱敏；执行后采集请求体/响应体；区分方法返回与真实提交结果，外层存在活动事务时延后至
 * {@code afterCompletion} 按最终提交结果落盘，无法登记回调或状态未知时不判为成功。
 * body 序列化经 {@link LogJsonSupport}，任何序列化异常静默降级不影响业务。</p>
 *
 * @author ycr
 */
@Slf4j
@Aspect
@Order(YcrAspectOrder.LOG)
public class LogAspect {

    /** 脱敏占位 */
    private static final String MASK = "******";
    /** 强制脱敏的请求头（不区分大小写），不受 sensitiveKeys 配置影响 */
    private static final Set<String> FORCE_MASK_HEADERS = Set.of("authorization", "proxy-authorization",
            "cookie", "set-cookie", "x-api-key", "idempotency-key");
    private static final boolean TX_PRESENT = ClassUtils.isPresent(
            "org.springframework.transaction.support.TransactionSynchronizationManager", LogAspect.class.getClassLoader());

    private final LogHandler logHandler;
    private final LogProperties properties;
    /** 异步执行器，可为 null：null 时退化为同步落库 */
    private final Executor executor;
    private final LogJsonSupport jsonSupport;
    private final IpRegionResolver ipRegionResolver;
    private final MeterRegistry meterRegistry;
    /** 预先小写化的敏感键，匹配时不区分大小写 */
    private final Set<String> sensitiveKeys;

    public LogAspect(LogHandler logHandler, LogProperties properties, Executor executor,
                     LogJsonSupport jsonSupport, IpRegionResolver ipRegionResolver) {
        this(logHandler, properties, executor, jsonSupport, ipRegionResolver, null);
    }

    public LogAspect(LogHandler logHandler, LogProperties properties, Executor executor,
                     LogJsonSupport jsonSupport, IpRegionResolver ipRegionResolver,
                     MeterRegistry meterRegistry) {
        this.logHandler = logHandler;
        this.properties = properties;
        this.executor = executor;
        this.jsonSupport = jsonSupport;
        this.ipRegionResolver = ipRegionResolver;
        this.meterRegistry = meterRegistry;
        this.sensitiveKeys = properties.getSensitiveKeys().stream()
                .map(k -> k.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }

    @Around("@annotation(com.ycr.framework.log.annotation.Log) || @within(com.ycr.framework.log.annotation.Log)")
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        Log logAnnotation = resolveLogAnnotation(joinPoint);
        // 注解标记忽略：直接放行，不记录
        if (logAnnotation.ignore()) {
            return joinPoint.proceed();
        }

        LogRecord record = new LogRecord();
        record.setOperateTime(LocalDateTime.now());
        long startTime = System.currentTimeMillis();

        // 执行前同步采集，确保异步落库时上下文不丢
        Set<Include> includes = resolveIncludes(logAnnotation);
        fillMethodInfo(joinPoint, logAnnotation, record);
        fillRequestInfo(record, includes);
        fillOperatorInfo(record);
        if (includes.contains(Include.REQUEST_BODY)) {
            record.setRequestBody(serializeRequestBody(joinPoint));
        }

        boolean deferred = false;
        LogRecord previous = pending.get();
        pending.set(record);
        try {
            Object result = joinPoint.proceed();
            if (includes.contains(Include.RESPONSE_BODY)) {
                record.setResponseBody(jsonSupport.serialize(result, properties.getMaxBodyLength()));
            }
            if (record.getStatus() != null) {
                // 内层独立事务已完成，不能再绑定到恢复后的外层事务。
                return result;
            }
            if (TX_PRESENT && TransactionCallback.active()) {
                deferred = TransactionCallback.register(this, record, startTime);
                if (!deferred) {
                    markFailure(record, "无法登记事务完成回调，无法确认操作已提交");
                }
            } else {
                record.setStatus(200);
            }
            return result;
        } catch (Throwable e) {
            // 异常原文可能携带 SQL、凭据或请求载荷，审计只留类型，排障通过 Trace 关联。
            markFailure(record, e.getClass().getSimpleName());
            throw e;
        } finally {
            if (previous == null) {
                pending.remove();
            } else {
                pending.set(previous);
            }
            if (!deferred) {
                record.setElapsedTime(System.currentTimeMillis() - startTime);
                dispatch(record);
            }
        }
    }

    private final ThreadLocal<LogRecord> pending = new ThreadLocal<>();

    /** 内层事务先于方法返回结束，只记录最终状态，仍由切面在退出时投递一次。 */
    public static final class CompletionListener implements TransactionExecutionListener {
        private final LogAspect aspect;

        public CompletionListener(LogAspect aspect) {
            this.aspect = aspect;
        }

        @Override
        public void afterBegin(TransactionExecution tx, Throwable failure) {
            LogRecord record = aspect.pending.get();
            if (record != null && failure == null && tx.isNewTransaction()) {
                aspect.pending.remove();
                if (!TransactionCallback.register(aspect, record, null)) {
                    aspect.markFailure(record, "无法登记事务完成回调，无法确认操作已提交");
                }
            }
        }
    }

    // 通过内部类隔离可选 spring-tx，避免无事务应用加载切面时触发 JVM 类型校验。
    private record TransactionCallback(LogAspect aspect, LogRecord record, Long startTime)
            implements TransactionSynchronization {
        static boolean active() {
            return TransactionSynchronizationManager.isActualTransactionActive();
        }

        static boolean register(LogAspect aspect, LogRecord record, Long startTime) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                return false;
            }
            try {
                TransactionSynchronizationManager.registerSynchronization(new TransactionCallback(aspect, record, startTime));
                return true;
            } catch (IllegalStateException ex) {
                log.warn("无法登记审计日志事务回调", ex);
                return false;
            }
        }

        @Override
        public void afterCompletion(int status) {
            if (status == STATUS_COMMITTED) {
                record.setStatus(200);
            } else {
                aspect.markFailure(record, status == STATUS_ROLLED_BACK
                        ? "外层事务已回滚，操作未生效" : "外层事务完成状态未知，无法确认操作已提交");
            }
            if (startTime != null) {
                record.setElapsedTime(System.currentTimeMillis() - startTime);
                aspect.dispatch(record);
            }
        }
    }

    private void markFailure(LogRecord record, String errorMsg) {
        if (record.getStatus() != null && record.getStatus() == 500) {
            record.setErrorMsg(errorMsg);
            return;
        }
        record.setStatus(500);
        record.setErrorMsg(errorMsg);
        if (meterRegistry != null) {
            meterRegistry.counter("ycr.log.error.total",
                    "module", StrUtil.blankToDefault(record.getModule(), "default")).increment();
        }
    }

    private Log resolveLogAnnotation(JoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        Log methodLog = method.getAnnotation(Log.class);
        if (methodLog != null) {
            return methodLog;
        }
        return joinPoint.getTarget().getClass().getAnnotation(Log.class);
    }

    /** 同步/异步分发，异步执行器缺失时退化为同步 */
    private void dispatch(LogRecord record) {
        if (properties.isAsync() && executor != null) {
            try {
                executor.execute(() -> safeHandle(record));
            } catch (Exception e) {
                log.error("操作日志异步分发失败", e);
            }
        } else {
            safeHandle(record);
        }
    }

    /** 兜住处理器异常，避免影响业务主流程 */
    private void safeHandle(LogRecord record) {
        try {
            logHandler.handle(record);
        } catch (Exception e) {
            log.error("操作日志记录失败", e);
        }
    }

    private void fillMethodInfo(JoinPoint joinPoint, Log logAnnotation, LogRecord record) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        record.setClassName(joinPoint.getTarget().getClass().getName());
        record.setMethodName(method.getName());
        record.setDescription(StrUtil.isNotBlank(logAnnotation.value()) ? logAnnotation.value() : method.getName());

        // 模块：方法级优先，空则回退类级 @Log
        String module = logAnnotation.module();
        if (StrUtil.isBlank(module)) {
            Log classLog = joinPoint.getTarget().getClass().getAnnotation(Log.class);
            if (classLog != null && StrUtil.isNotBlank(classLog.module())) {
                module = classLog.module();
            }
        }
        record.setModule(module);
    }

    private void fillRequestInfo(LogRecord record, Set<Include> includes) {
        ServletRequestAttributes attributes =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return;
        }
        HttpServletRequest request = attributes.getRequest();
        record.setRequestMethod(request.getMethod());
        record.setRequestUrl(request.getRequestURI());

        // 客户端 IP：IP_ADDRESS 或 IP_REGION 任一需要时解析
        if (includes.contains(Include.IP_ADDRESS) || includes.contains(Include.IP_REGION)) {
            String ip = getClientIp(request);
            if (includes.contains(Include.IP_ADDRESS)) {
                record.setClientIp(ip);
            }
            if (includes.contains(Include.IP_REGION) && StrUtil.isNotBlank(ip)) {
                try {
                    record.setIpRegion(ipRegionResolver.resolve(ip));
                } catch (Exception e) {
                    log.debug("IP 归属地解析失败", e);
                }
            }
        }
        if (includes.contains(Include.REQUEST_PARAMS)) {
            record.setRequestParams(maskAndFormat(request.getParameterMap()));
        }
        if (includes.contains(Include.REQUEST_HEADERS)) {
            record.setRequestHeaders(maskHeaders(request));
        }
        if (includes.contains(Include.BROWSER) || includes.contains(Include.OS)) {
            fillUserAgent(request, record, includes);
        }
    }

    private void fillUserAgent(HttpServletRequest request, LogRecord record, Set<Include> includes) {
        String uaStr = request.getHeader("User-Agent");
        if (StrUtil.isBlank(uaStr)) {
            return;
        }
        try {
            UserAgent ua = UserAgentUtil.parse(uaStr);
            if (includes.contains(Include.BROWSER) && ua.getBrowser() != null && !ua.getBrowser().isUnknown()) {
                record.setBrowser(ua.getBrowser().getName());
            }
            if (includes.contains(Include.OS) && ua.getOs() != null && !ua.getOs().isUnknown()) {
                record.setOs(ua.getOs().getName());
            }
        } catch (Exception e) {
            log.debug("User-Agent 解析失败", e);
        }
    }

    /** 序列化被 @RequestBody 标注的参数（按注解全限定名匹配，避免类加载耦合）。 */
    private String serializeRequestBody(ProceedingJoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Annotation[][] paramAnnotations = signature.getMethod().getParameterAnnotations();
        Object[] args = joinPoint.getArgs();
        for (int i = 0; i < paramAnnotations.length; i++) {
            for (Annotation a : paramAnnotations[i]) {
                if ("org.springframework.web.bind.annotation.RequestBody".equals(a.annotationType().getName())) {
                    return jsonSupport.serialize(args[i], properties.getMaxBodyLength());
                }
            }
        }
        return null;
    }

    private void fillOperatorInfo(LogRecord record) {
        UserContext userContext = UserContextHolder.get();
        if (userContext != null) {
            record.setOperatorId(userContext.getUserId());
            record.setOperatorName(userContext.getUsername());
            record.setTenantId(userContext.getTenantId());
            record.setClientId(userContext.getClientId());
        }
        record.setTraceId(TraceUtils.getTraceId());
    }

    /** 全局采集项叠加注解 includes/excludes */
    private Set<Include> resolveIncludes(Log logAnnotation) {
        Set<Include> includes = EnumSet.noneOf(Include.class);
        includes.addAll(properties.getIncludes());
        includes.addAll(Arrays.asList(logAnnotation.includes()));
        Arrays.asList(logAnnotation.excludes()).forEach(includes::remove);
        return includes;
    }

    /** 拼接参数为 k=v&...，敏感键脱敏 */
    private String maskAndFormat(Map<String, String[]> parameterMap) {
        StringJoiner joiner = new StringJoiner("&");
        parameterMap.forEach((key, values) -> {
            String value = isSensitive(key) ? MASK : String.join(",", values);
            joiner.add(key + "=" + value);
        });
        return joiner.toString();
    }

    /** 遍历请求头，强制脱敏鉴权头 + sensitiveKeys 命中头。 */
    private String maskHeaders(HttpServletRequest request) {
        StringJoiner joiner = new StringJoiner("&");
        Enumeration<String> names = request.getHeaderNames();
        if (names == null) {
            return "";
        }
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            String lower = name.toLowerCase(Locale.ROOT);
            String value = (FORCE_MASK_HEADERS.contains(lower) || sensitiveKeys.contains(lower))
                    ? MASK : request.getHeader(name);
            joiner.add(name + "=" + value);
        }
        return joiner.toString();
    }

    private boolean isSensitive(String key) {
        return key != null && sensitiveKeys.contains(key.toLowerCase(Locale.ROOT));
    }

    /** 仅取直连来源地址，不盲信 X-Forwarded-For / X-Real-IP 等客户端可伪造转发头 */
    private String getClientIp(HttpServletRequest request) {
        return request.getRemoteAddr();
    }
}
