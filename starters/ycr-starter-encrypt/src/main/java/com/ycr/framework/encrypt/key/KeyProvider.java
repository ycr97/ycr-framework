package com.ycr.framework.encrypt.key;

import javax.crypto.spec.SecretKeySpec;

/**
 * 加密密钥提供者 SPI。
 *
 * <p>解耦密钥来源与加密引擎：默认实现 {@link StaticKeyProvider} 从应用配置加载静态密钥环；
 * 企业接入 KMS / Vault / 配置中心时仅需注册自定义 {@link KeyProvider} Bean 即可自动接管。
 * 密钥不可用时必须抛出异常（fail-closed），严禁退回明文或硬编码默认值，且不得在异常/日志中输出密钥原文。</p>
 *
 * @author ycr
 */
public interface KeyProvider {

    /**
     * 获取当前用于写入加密的 key-id（支持动态轮换）
     */
    String currentKeyId();

    /**
     * 按 key-id 获取 AES 密钥；key-id 不存在或不可用时返回 {@code null} 或抛异常（调用方 fail-closed）
     */
    SecretKeySpec getKey(String keyId);

    /**
     * 历史无前缀 AES-CBC 密文的解密 key-id，默认与 {@link #currentKeyId()} 一致
     */
    default String legacyKeyId() {
        return currentKeyId();
    }
}
