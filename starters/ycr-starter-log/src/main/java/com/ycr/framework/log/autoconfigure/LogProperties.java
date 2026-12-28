package com.ycr.framework.log.autoconfigure;

import com.ycr.framework.log.enums.Include;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashSet;
import java.util.Set;

/**
 * 操作日志配置
 *
 * @author ycr
 */
@Data
@ConfigurationProperties(prefix = "ycr.log")
public class LogProperties {

    /**
     * 是否启用操作日志，默认启用。设为 {@code false} 关闭整条切面链路。
     */
    private boolean enabled = true;

    /**
     * 是否异步落库，默认 {@code false}（同步，取稳妥侧）。
     */
    private boolean async = false;

    /**
     * 全局默认采集项，{@code @Log} 注解的 includes/excludes 在此基础上增减。默认仅采集 IP。
     */
    private Set<Include> includes = new HashSet<>(Set.of(Include.IP_ADDRESS));

    /**
     * 敏感参数键名（不区分大小写），命中后值脱敏为 {@code ******}，避免明文落库泄露。
     */
    private Set<String> sensitiveKeys = new HashSet<>(Set.of("password", "pwd", "idCard", "email", "phone",
            "token", "accessToken", "access_token", "refreshToken", "refresh_token", "secret", "apiKey", "authorization"));

    /**
     * 请求体/响应体序列化的截断上限（字符数），默认 2000，防大 body 撑爆日志。
     */
    private int maxBodyLength = 2000;
}
