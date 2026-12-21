package com.ycr.framework.rpc.client;

import com.ycr.framework.context.autoconfigure.ContextProperties;
import com.ycr.framework.context.sign.ContextHeaderSigner;
import com.ycr.framework.rpc.autoconfigure.RpcProperties;
import com.ycr.framework.rpc.error.RpcResponseErrorHandler;
import com.ycr.framework.rpc.interceptor.RpcContextRequestInterceptor;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * YCR 原生 RPC 客户端工厂（Spring Boot 4 {@link RestClient} + {@code @HttpExchange}）。
 *
 * <p>一行代码即可构建带零信任上下文签名、白名单隔离、TraceId 透传与统一错误解码的
 * {@link RestClient} 或声明式 {@code @HttpExchange} 客户端代理。</p>
 *
 * @author ycr
 */
public class YcrRpcClientFactory {

    private final RestClient.Builder baseBuilder;
    private final RpcProperties rpcProperties;
    private final ContextProperties contextProperties;
    private final ContextHeaderSigner signer;
    private final RpcResponseErrorHandler errorHandler;

    public YcrRpcClientFactory(RestClient.Builder baseBuilder,
                               RpcProperties rpcProperties,
                               ContextProperties contextProperties,
                               ContextHeaderSigner signer,
                               RpcResponseErrorHandler errorHandler) {
        this.baseBuilder = baseBuilder;
        this.rpcProperties = rpcProperties;
        this.contextProperties = contextProperties;
        this.signer = signer;
        this.errorHandler = errorHandler;
    }

    /**
     * 为指定下游服务构建配置好安全拦截器与错误解码的 {@link RestClient}。
     */
    public RestClient createRestClient(String targetService, String baseUrl) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout((int) rpcProperties.getConnectTimeout().toMillis());
        requestFactory.setReadTimeout((int) rpcProperties.getReadTimeout().toMillis());

        RestClient.Builder builder = baseBuilder.clone()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .requestInterceptor(new RpcContextRequestInterceptor(
                        targetService, rpcProperties, contextProperties, signer));

        if (rpcProperties.isErrorDecoderEnabled()) {
            builder.defaultStatusHandler(HttpStatusCode::isError, errorHandler::handleError);
        }
        return builder.build();
    }

    /**
     * 为声明式 {@code @HttpExchange} 接口创建代理客户端。
     */
    public <T> T createHttpProxy(Class<T> serviceType, String targetService, String baseUrl) {
        RestClient restClient = createRestClient(targetService, baseUrl);
        HttpServiceProxyFactory factory = HttpServiceProxyFactory
                .builderFor(RestClientAdapter.create(restClient))
                .build();
        return factory.createClient(serviceType);
    }
}
