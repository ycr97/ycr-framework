package com.ycr.framework.rpc.autoconfigure;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 微服务 RPC 调用安全配置（基于 Spring Boot 4 原生 RestClient / @HttpExchange）。
 *
 * @author ycr
 */
@Data
@ConfigurationProperties(prefix = "ycr.rpc")
public class RpcProperties {

    /**
     * 是否向内部服务白名单透传用户/租户/应用上下文与签名头（Level 2 默认关闭）
     */
    private boolean contextPassEnabled = false;

    /**
     * 允许接收内部身份上下文或原始 Authorization Token 的下游服务名白名单（与目标服务 audience 绑定）
     */
    private Set<String> internalClients = new LinkedHashSet<>();

    /**
     * 是否透传原始 Authorization 请求头（仅对白名单内服务生效，默认关闭）
     */
    private boolean tokenPassEnabled = false;

    /**
     * 是否透传语言头，默认开启
     */
    private boolean localePassEnabled = true;

    /**
     * 语言头名称，默认 Accept-Language
     */
    private String languageHeader = "Accept-Language";

    /**
     * 是否将下游 4xx/5xx 的统一 {@code R} 响应解码为 {@code BizException}/{@code SysException}
     */
    private boolean errorDecoderEnabled = true;

    /**
     * 默认连接超时
     */
    private Duration connectTimeout = Duration.ofSeconds(5);

    /**
     * 默认读取超时
     */
    private Duration readTimeout = Duration.ofSeconds(15);

    public boolean isInternalClient(String targetService) {
        return targetService != null && !targetService.isBlank() && internalClients.contains(targetService);
    }
}
