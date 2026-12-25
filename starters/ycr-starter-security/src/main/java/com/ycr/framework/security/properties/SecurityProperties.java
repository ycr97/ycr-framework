package com.ycr.framework.security.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 通用安全授权与入口保护配置属性。
 *
 * <ul>
 *     <li>{@code ycr.security.enabled}：Level 1 注解授权切面开关，默认开启，可显式设为 {@code false} 关闭；</li>
 *     <li>{@code ycr.security.route-protection-enabled}：Level 2 全局路由入口保护开关，默认关闭，须显式设为 {@code true} 开启；</li>
 *     <li>{@code ycr.security.permit-paths}：全局路由保护启用时允许匿名放行的公开路径（默认包含 {@code /error}）。</li>
 * </ul>
 *
 * @author ycr
 */
@Data
@ConfigurationProperties(prefix = "ycr.security")
public class SecurityProperties {

    /** 是否启用 @Require* 方法授权切面（Level 1，默认开启）。 */
    private boolean enabled = true;

    /** 是否启用全局 MVC 路由入口认证保护（Level 2，默认关闭，显式开启）。 */
    private boolean routeProtectionEnabled = false;

    /** 允许匿名访问的公开路径；默认包含 /error，防止错误分派二次触发认证。 */
    private List<String> permitPaths = new ArrayList<>(List.of("/error"));
}
