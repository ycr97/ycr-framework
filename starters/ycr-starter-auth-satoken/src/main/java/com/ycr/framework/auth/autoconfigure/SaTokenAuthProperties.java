package com.ycr.framework.auth.autoconfigure;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * YCR Sa-Token 本地认证适配器配置。
 *
 * <p>公开路径与全局路由保护已统一迁移至 {@code ycr.security.permit-paths} 与
 * {@code ycr.security.route-protection-enabled}。</p>
 *
 * @author ycr
 */
@Data
@ConfigurationProperties(prefix = "ycr.auth.satoken")
public class SaTokenAuthProperties {

    /** 是否启用 YCR Sa-Token 认证适配器。 */
    private boolean enabled;

    /** 登录会话存储。 */
    private SessionStore sessionStore = SessionStore.MEMORY;

    /** 认证域；Redis 模式必填，相同值表示显式共享登录态。 */
    private String authDomain;

    public enum SessionStore {
        /** 进程内会话，仅适合本地开发、测试或明确的单实例应用。 */
        MEMORY,
        /** 基于现有 RedissonClient 的分布式会话。 */
        REDIS
    }
}
