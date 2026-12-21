package com.ycr.framework.rpc;

import com.ycr.framework.context.autoconfigure.ContextProperties;
import com.ycr.framework.context.constant.ContextHeaderConstants;
import com.ycr.framework.context.enums.SecurityMode;
import com.ycr.framework.context.holder.TenantContextHolder;
import com.ycr.framework.context.holder.UserContextHolder;
import com.ycr.framework.context.model.TenantContext;
import com.ycr.framework.context.model.UserContext;
import com.ycr.framework.context.exception.ContextAuthException;
import com.ycr.framework.context.resolver.SignedHeaderUserContextResolver;
import com.ycr.framework.context.resolver.UserContextResolveRequest;
import com.ycr.framework.context.sign.ContextHeaderSigner;
import com.ycr.framework.context.sign.ContextReplayGuard;
import com.ycr.framework.core.exception.BizException;
import com.ycr.framework.core.exception.SysException;
import com.ycr.framework.rpc.autoconfigure.RpcAutoConfiguration;
import com.ycr.framework.rpc.autoconfigure.RpcProperties;
import com.ycr.framework.rpc.client.YcrRpcClientFactory;
import com.ycr.framework.rpc.error.RpcResponseErrorHandler;
import com.ycr.framework.rpc.interceptor.RpcContextRequestInterceptor;
import com.ycr.framework.trace.util.TraceUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPC 零信任签名透传与下游校验闭环测试。
 *
 * @author ycr
 */
class RpcSecurityRoundTripTest {

    private static final String SIGN_SECRET = "0123456789abcdef0123456789abcdef";

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        TraceUtils.removeTraceId();
    }

    @Test
    @DisplayName("白名单内下游应携带有效 HMAC 签名并通过下游 SignedHeaderUserContextResolver 验签")
    void shouldSignAndVerifyRoundTripForAllowlistedInternalService() throws Exception {
        UserContext user = new UserContext();
        user.setUserId(1001L);
        user.setUsername("alice");
        user.setTenantId(88L);
        user.setRoles(Set.of("admin"));
        user.setPermissions(Set.of("order:read"));
        UserContextHolder.set(user);
        TenantContext tenant = new TenantContext();
        tenant.setTenantId(88L);
        tenant.setTenantCode("t-88");
        TenantContextHolder.set(tenant);
        TraceUtils.setTraceId("trace-rpc-001");

        RpcProperties rpcProperties = new RpcProperties();
        rpcProperties.setContextPassEnabled(true);
        rpcProperties.setInternalClients(Set.of("order-service"));

        ContextProperties contextProperties = new ContextProperties();
        contextProperties.getHeaderSign().setEnabled(true);
        contextProperties.getHeaderSign().setSecret(SIGN_SECRET);
        contextProperties.getHeaderSign().setAudience("order-service");

        ContextHeaderSigner signer = new ContextHeaderSigner();
        RpcContextRequestInterceptor interceptor = new RpcContextRequestInterceptor(
                "order-service", rpcProperties, contextProperties, signer);

        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, URI.create("http://order-service/api/orders/1"));
        interceptor.intercept(request, new byte[0], (req, body) -> new MockClientHttpResponse(new byte[0], HttpStatus.OK));

        HttpHeaders sent = request.getHeaders();
        assertThat(sent.getFirst(ContextHeaderConstants.HEADER_USER_ID)).isEqualTo("1001");
        assertThat(sent.getFirst(ContextHeaderConstants.HEADER_CONTEXT_AUDIENCE)).isEqualTo("order-service");
        assertThat(sent.getFirst(TraceUtils.HEADER_TRACE_ID)).isEqualTo("trace-rpc-001");
        assertThat(sent.getFirst(contextProperties.getHeaderSign().getSignatureHeader())).isNotBlank();

        // 下游验签闭环验证（含重放拦截验证）
        MockHttpServletRequest servletReq = new MockHttpServletRequest("GET", "/api/orders/1");
        sent.forEach((k, v) -> {
            if (!v.isEmpty()) {
                servletReq.addHeader(k, v.getFirst());
            }
        });
        java.util.Set<String> seenNonces = new java.util.HashSet<>();
        ContextReplayGuard inMemoryGuard = (nonce, ttl) -> !seenNonces.add(nonce);
        SignedHeaderUserContextResolver resolver = new SignedHeaderUserContextResolver(
                contextProperties, signer, inMemoryGuard);
        UserContextResolveRequest downstreamReq = new UserContextResolveRequest(
                servletReq, SecurityMode.GATEWAY_TRUST, "trace-rpc-001");

        UserContext resolved = resolver.resolve(downstreamReq);
        assertThat(resolved).isNotNull();
        assertThat(resolved.getUserId()).isEqualTo(1001L);
        assertThat(resolved.getUsername()).isEqualTo("alice");
        assertThat(resolved.getTenantId()).isEqualTo(88L);
        assertThat(resolved.getRoles()).containsExactly("admin");

        // 重放同一批签名头必须被拒绝
        assertThatThrownBy(() -> resolver.resolve(downstreamReq))
                .isInstanceOf(ContextAuthException.class);
    }

    @Test
    @DisplayName("非白名单外部服务绝不泄露用户身份头，仅透传 TraceId")
    void shouldNotLeakIdentityHeadersToNonAllowlistedExternalClient() throws Exception {
        UserContext user = new UserContext();
        user.setUserId(1001L);
        user.setUsername("alice");
        UserContextHolder.set(user);
        TraceUtils.setTraceId("trace-ext-002");

        RpcProperties rpcProperties = new RpcProperties();
        rpcProperties.setContextPassEnabled(true);
        rpcProperties.setInternalClients(Set.of("order-service"));

        ContextProperties contextProperties = new ContextProperties();
        contextProperties.getHeaderSign().setSecret(SIGN_SECRET);

        RpcContextRequestInterceptor interceptor = new RpcContextRequestInterceptor(
                "third-party-api", rpcProperties, contextProperties, new ContextHeaderSigner());

        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, URI.create("https://api.example.com/v1/ping"));
        interceptor.intercept(request, new byte[0], (req, body) -> new MockClientHttpResponse(new byte[0], HttpStatus.OK));

        HttpHeaders sent = request.getHeaders();
        assertThat(sent.getFirst(ContextHeaderConstants.HEADER_USER_ID)).isNull();
        assertThat(sent.getFirst(ContextHeaderConstants.HEADER_USERNAME)).isNull();
        assertThat(sent.getFirst(contextProperties.getHeaderSign().getSignatureHeader())).isNull();
        assertThat(sent.getFirst(TraceUtils.HEADER_TRACE_ID)).isEqualTo("trace-ext-002");
    }

    @Test
    @DisplayName("统一错误解码器应将 4xx R 响应还原为 BizException，5xx 还原为 SysException")
    void shouldDecodeDownstreamErrorResponses() {
        RpcResponseErrorHandler handler = new RpcResponseErrorHandler(new ObjectMapper());
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST, URI.create("http://order-service/api/orders"));

        MockClientHttpResponse badRequest = new MockClientHttpResponse(
                "{\"code\":\"ORDER_404\",\"msg\":\"订单不存在\"}".getBytes(StandardCharsets.UTF_8),
                HttpStatus.NOT_FOUND);
        badRequest.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        assertThatThrownBy(() -> handler.handleError(request, badRequest))
                .isInstanceOf(BizException.class)
                .hasMessage("[远程调用] 订单不存在")
                .extracting(ex -> ((BizException) ex).getCode(), ex -> ((BizException) ex).getHttpStatus())
                .containsExactly("ORDER_404", 404);

        MockClientHttpResponse serverError = new MockClientHttpResponse(
                "{\"code\":\"SYS_500\",\"msg\":\"库存服务超时\"}".getBytes(StandardCharsets.UTF_8),
                HttpStatus.INTERNAL_SERVER_ERROR);
        assertThatThrownBy(() -> handler.handleError(request, serverError))
                .isInstanceOf(SysException.class)
                .hasMessage("[远程调用] 库存服务超时");
    }

    @Test
    @DisplayName("RpcAutoConfiguration 应装配 YcrRpcClientFactory 且允许创建 RestClient")
    void shouldAutoConfigureRpcClientFactory() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        com.ycr.framework.context.autoconfigure.ContextAutoConfiguration.class,
                        RpcAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasSingleBean(YcrRpcClientFactory.class);
                    RestClient client = context.getBean(YcrRpcClientFactory.class)
                            .createRestClient("order-service", "http://127.0.0.1:8081");
                    assertThat(client).isNotNull();
                });
    }
}
