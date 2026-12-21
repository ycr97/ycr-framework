package com.ycr.framework.idempotent.autoconfigure;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 幂等配置
 *
 * @author ycr
 */
@Data
@ConfigurationProperties(prefix = "ycr.idempotent")
public class IdempotentProperties {

    /**
     * 是否启用幂等切面（Level 1 注解触发能力，默认开启；可设为 {@code false} 关闭）
     */
    private boolean enabled = true;

    /**
     * 幂等键前缀
     */
    private String keyPrefix = "ycr:idempotent";

    /**
     * 未显式指定 {@code @Idempotent.key} 时优先读取的请求头名
     */
    private String idempotencyHeader = "Idempotency-Key";
}
