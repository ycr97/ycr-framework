package com.ycr.framework.rpc.autoconfigure;

import com.ycr.framework.context.autoconfigure.ContextProperties;
import com.ycr.framework.context.sign.ContextHeaderSigner;
import com.ycr.framework.rpc.client.YcrRpcClientFactory;
import com.ycr.framework.rpc.error.RpcResponseErrorHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * 微服务 RPC 自动配置（Spring Boot 4 原生 RestClient / @HttpExchange）。
 *
 * @author ycr
 */
@AutoConfiguration
@ConditionalOnClass(RestClient.class)
@EnableConfigurationProperties(RpcProperties.class)
public class RpcAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public RpcResponseErrorHandler rpcResponseErrorHandler(ObjectProvider<ObjectMapper> objectMapperProvider) {
        return new RpcResponseErrorHandler(objectMapperProvider.getIfAvailable(ObjectMapper::new));
    }

    @Bean
    @ConditionalOnMissingBean
    public YcrRpcClientFactory ycrRpcClientFactory(ObjectProvider<RestClient.Builder> builderProvider,
                                                   RpcProperties rpcProperties,
                                                   ContextProperties contextProperties,
                                                   ContextHeaderSigner signer,
                                                   RpcResponseErrorHandler errorHandler) {
        RestClient.Builder builder = builderProvider.getIfAvailable(RestClient::builder);
        return new YcrRpcClientFactory(builder, rpcProperties, contextProperties, signer, errorHandler);
    }
}
