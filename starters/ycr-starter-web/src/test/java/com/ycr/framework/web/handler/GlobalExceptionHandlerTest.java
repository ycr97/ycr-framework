package com.ycr.framework.web.handler;

import com.ycr.framework.core.exception.BizException;
import com.ycr.framework.core.exception.SysException;
import com.ycr.framework.core.model.R;
import com.ycr.framework.trace.filter.TraceFilter;
import com.ycr.framework.trace.util.TraceUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
    @DisplayName("处理SysException_不应回显内部消息并应保留安全错误码与日志Trace")
    void shouldReturnHttp500ForSysExceptionWithoutLeakingInternalMessage(CapturedOutput output) {
        MDC.put("traceId", "trace-sys-001");
        MDC.put("requestId", "req-sys-001");
        MDC.put("userId", "1001");

        R<Void> response = handler.handleSysException(
                new SysException("SYS_001", "jdbc:mysql://10.0.0.1/prod 密码校验失败"));

        assertEquals("SYS_001", response.getCode());
        assertEquals("系统繁忙，请稍后再试", response.getMsg());
        assertThat(response.getMsg()).doesNotContain("jdbc:mysql").doesNotContain("密码");
        assertFalse(response.isSuccess());

        assertThat(output).contains("event=system_exception")
                .contains("traceId=trace-sys-001")
                .contains("requestId=req-sys-001")
                .contains("code=SYS_001")
                .contains("httpStatus=500")
                .contains("jdbc:mysql://10.0.0.1/prod 密码校验失败");
    }

    @Test
    @DisplayName("处理非法或空白code的SysException_应安全回退500且不泄露原文")
    void shouldFallbackTo500WhenSysExceptionCodeIsUnsafe() {
        R<Void> blankCode = handler.handleSysException(new SysException("   ", "内部敏感错误"));
        assertEquals("500", blankCode.getCode());
        assertEquals("系统繁忙，请稍后再试", blankCode.getMsg());
        assertFalse(blankCode.isSuccess());

        R<Void> unsafeCode = handler.handleSysException(
                new SysException("SQL error: select * from secret", "内部敏感错误"));
        assertEquals("500", unsafeCode.getCode());
        assertEquals("系统繁忙，请稍后再试", unsafeCode.getMsg());
        assertThat(unsafeCode.getCode()).doesNotContain("secret");

        R<Void> successCode = handler.handleSysException(new SysException(" 200 ", "内部错误"));
        assertEquals("500", successCode.getCode());
        assertFalse(successCode.isSuccess());
    }

    @Test
    @DisplayName("MVC链路抛出SysException_应返回HTTP500、保留安全错误码与Trace响应头且不回显内部消息")
    void shouldReturn500WithTraceAndSafeCodeOverMvc(CapturedOutput output) throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new FailingController())
                .setControllerAdvice(handler)
                .addFilters(new TraceFilter(TraceUtils.HEADER_TRACE_ID, TraceUtils.HEADER_REQUEST_ID))
                .build();

        String body = mockMvc.perform(get("/fail/sys")
                        .header(TraceUtils.HEADER_TRACE_ID, "trace-mvc-500"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(TraceUtils.HEADER_TRACE_ID, "trace-mvc-500"))
                .andExpect(jsonPath("$.code").value("SYS_DB_001"))
                .andExpect(jsonPath("$.msg").value("系统繁忙，请稍后再试"))
                .andExpect(jsonPath("$.success").value(false))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(body).doesNotContain("internal-secret-sql");
        assertThat(output).contains("event=system_exception")
                .contains("traceId=trace-mvc-500")
                .contains("code=SYS_DB_001")
                .contains("httpStatus=500")
                .contains("internal-secret-sql");
    }

    @RestController
    static class FailingController {

        @GetMapping("/fail/sys")
        R<Void> failSys() {
            throw new SysException("SYS_DB_001", "internal-secret-sql");
        }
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
