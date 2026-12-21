package com.ycr.framework.web.handler;

import com.ycr.framework.core.exception.BizException;
import com.ycr.framework.core.exception.SysException;
import com.ycr.framework.core.model.R;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    @DisplayName("处理BizException_应返回HTTP400与业务错误码")
    void shouldReturnHttp400ForBizException() {
        ResponseEntity<R<Void>> response = handler.handleBizException(new BizException("USER_001", "用户不存在"));

        assertEquals(400, response.getStatusCode().value());
        assertEquals("USER_001", response.getBody().getCode());
        assertEquals("用户不存在", response.getBody().getMsg());
        assertFalse(response.getBody().isSuccess());
    }

    @Test
    @DisplayName("处理带自定义HTTP状态的BizException_状态应跟随")
    void shouldFollowCustomHttpStatusOnBizException() {
        ResponseEntity<R<Void>> response = handler.handleBizException(new CustomStatusException(429, "429", "操作过于频繁"));

        assertEquals(429, response.getStatusCode().value());
        assertEquals("429", response.getBody().getCode());
    }

    @Test
    @DisplayName("处理401业务异常_应返回HTTP401")
    void shouldReturnHttp401ForUnauthorizedBizException() {
        ResponseEntity<R<Void>> response = handler.handleBizException(
                new CustomStatusException(401, "AUTH_UNAUTHORIZED", "未登录"));

        assertEquals(401, response.getStatusCode().value());
        assertEquals("AUTH_UNAUTHORIZED", response.getBody().getCode());
    }

    @Test
    @DisplayName("处理403业务异常_应返回HTTP403")
    void shouldReturnHttp403ForForbiddenBizException() {
        ResponseEntity<R<Void>> response = handler.handleBizException(
                new CustomStatusException(403, "AUTH_FORBIDDEN", "无权限"));

        assertEquals(403, response.getStatusCode().value());
        assertEquals("AUTH_FORBIDDEN", response.getBody().getCode());
    }

    static class CustomStatusException extends BizException {
        CustomStatusException(int httpStatus, String code, String msg) {
            super(httpStatus, code, msg);
        }
    }

    @Test
    @DisplayName("处理SysException_应返回系统错误")
    void shouldReturnHttp500ForSysException() {
        R<Void> response = handler.handleSysException(new SysException("SYS_001", "数据库异常"));

        assertEquals("500", response.getCode());
        assertEquals("数据库异常", response.getMsg());
        assertFalse(response.isSuccess());
    }

    @Test
    @DisplayName("处理未知异常_应返回通用错误")
    void shouldReturnGenericErrorForUnexpectedException() {
        R<Void> response = handler.handleException(new RuntimeException("未知异常"));

        assertEquals("500", response.getCode());
    }

    @Test
    @DisplayName("业务异常日志应包含稳定事件字段")
    void shouldEmitStructuredBizExceptionLog(CapturedOutput output) {
        MDC.put("traceId", "trace-001");
        MDC.put("userId", "1001");

        handler.handleBizException(new BizException("USER_001", "用户不存在"));

        assertThat(output).contains("event=biz_exception")
                .contains("traceId=trace-001")
                .contains("userId=1001")
                .contains("code=USER_001");
    }
}
