package com.ycr.framework.context.autoconfigure;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 上下文模块配置。
 *
 * <p>内部签名身份协议、网关信任模式及双来源组合已从 {@code ycr-framework} 迁出，
 * 由独立扩展模块（如 {@code ycr-cloud}）通过扩展点接管。</p>
 *
 * @author ycr
 */
@Data
@ConfigurationProperties(prefix = "ycr.context")
public class ContextProperties {

}
