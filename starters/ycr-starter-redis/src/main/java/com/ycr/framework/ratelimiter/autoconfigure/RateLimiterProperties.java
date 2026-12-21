package com.ycr.framework.ratelimiter.autoconfigure;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 限流配置
 *
 * @author ycr
 */
@Data
@ConfigurationProperties(prefix = "ycr.ratelimiter")
public class RateLimiterProperties {

    /**
     * 是否启用限流切面（Level 1 注解触发能力，默认开启；可设为 {@code false} 关闭）
     */
    private boolean enabled = true;

    /**
     * 限流键前缀
     */
    private String keyPrefix = "ycr:ratelimiter";

    /**
     * 可信反向代理 IP 白名单（如 {@code 127.0.0.1}、网关内网地址）。
     * 仅当 {@code request.getRemoteAddr()} 命中该列表时才读取 {@code X-Forwarded-For} 首个客户端 IP，
     * 否则始终使用 {@code remoteAddr} 防止伪造头绕过限流。
     */
    private List<String> trustedProxies = new ArrayList<>();
}
