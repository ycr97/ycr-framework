package com.ycr.framework.web.handler;

import com.ycr.framework.core.exception.BizException;
import com.ycr.framework.core.exception.SysException;
import com.ycr.framework.core.model.R;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 全局异常处理器
 *
 * @author ycr
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final String DEFAULT_SYSTEM_ERROR_CODE = "500";
    private static final String DEFAULT_SYSTEM_ERROR_MESSAGE = "系统繁忙，请稍后再试";
    private static final Pattern SAFE_ERROR_CODE_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");

    @ExceptionHandler(BizException.class)
    public ResponseEntity<R<Void>> handleBizException(BizException e) {
        log.warn("event=biz_exception traceId={} requestId={} userId={} tenantId={} "
                        + "code={} httpStatus={} message={}",
                MDC.get("traceId"),
                MDC.get("requestId"),
                MDC.get("userId"),
                MDC.get("tenantId"),
                e.getCode(),
                e.getHttpStatus(),
                e.getMessage());
        // HTTP 状态跟随异常自带状态码（普通业务 400、限流 429、重复提交 409…），保持 code 与 HTTP 状态一致
        return ResponseEntity.status(e.getHttpStatus()).body(R.fail(e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(SysException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public R<Void> handleSysException(SysException e) {
        String safeCode = resolveSafeSystemCode(e.getCode());
        log.error("event=system_exception traceId={} requestId={} userId={} tenantId={} "
                        + "code={} httpStatus={} message={}",
                MDC.get("traceId"),
                MDC.get("requestId"),
                MDC.get("userId"),
                MDC.get("tenantId"),
                safeCode,
                HttpStatus.INTERNAL_SERVER_ERROR.value(),
                e.getMessage(),
                e);
        // 禁止向调用方回显内部异常信息，仅返回安全错误码与通用提示
        return R.fail(safeCode, DEFAULT_SYSTEM_ERROR_MESSAGE);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleValidException(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining(", "));
        logValidationException(message);
        return R.fail(400, message);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleConstraintViolationException(ConstraintViolationException e) {
        String message = e.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .collect(Collectors.joining(", "));
        logValidationException(message);
        return R.fail(400, message);
    }

    @ExceptionHandler(BindException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleBindException(BindException e) {
        String message = e.getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining(", "));
        logValidationException(message);
        return R.fail(400, message);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    public R<Void> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        return R.fail(405, "不支持的请求方法: " + e.getMethod());
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public R<Void> handleException(Exception e) {
        log.error("event=unexpected_exception traceId={} requestId={} userId={} tenantId={} "
                        + "httpStatus={} message={}",
                MDC.get("traceId"),
                MDC.get("requestId"),
                MDC.get("userId"),
                MDC.get("tenantId"),
                HttpStatus.INTERNAL_SERVER_ERROR.value(),
                e.getMessage(),
                e);
        return R.fail(DEFAULT_SYSTEM_ERROR_CODE, DEFAULT_SYSTEM_ERROR_MESSAGE);
    }

    private String resolveSafeSystemCode(String code) {
        if (code == null) {
            return DEFAULT_SYSTEM_ERROR_CODE;
        }
        String trimmed = code.trim();
        // R 按 code 判定成功，系统异常不能携带成功码。
        return !"200".equals(trimmed) && SAFE_ERROR_CODE_PATTERN.matcher(trimmed).matches()
                ? trimmed : DEFAULT_SYSTEM_ERROR_CODE;
    }

    private void logValidationException(String message) {
        log.warn("event=validation_exception traceId={} requestId={} userId={} tenantId={} "
                        + "httpStatus={} message={}",
                MDC.get("traceId"),
                MDC.get("requestId"),
                MDC.get("userId"),
                MDC.get("tenantId"),
                HttpStatus.BAD_REQUEST.value(),
                message);
    }
}
