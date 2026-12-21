package com.ycr.framework.encrypt.key;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 基于静态配置密钥环的默认 {@link KeyProvider} 实现。
 *
 * @author ycr
 */
public class StaticKeyProvider implements KeyProvider {

    public static final Pattern KEY_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private final String currentKeyId;
    private final String legacyKeyId;
    private final Map<String, SecretKeySpec> keys;

    public StaticKeyProvider(String currentKeyId, Map<String, String> keys, String legacyKeyId) {
        validateKeyId(currentKeyId);
        if (keys == null || keys.isEmpty()) {
            throw new IllegalArgumentException("AES 密钥环不能为空");
        }
        Map<String, SecretKeySpec> parsed = new LinkedHashMap<>();
        keys.forEach((keyId, keyValue) -> {
            validateKeyId(keyId);
            parsed.put(keyId, parseAesKey(keyValue));
        });
        if (!parsed.containsKey(currentKeyId)) {
            throw new IllegalArgumentException("current-key-id 在密钥环中不存在: " + currentKeyId);
        }
        String resolvedLegacyKeyId = legacyKeyId == null || legacyKeyId.isBlank()
                ? currentKeyId : legacyKeyId;
        if (!parsed.containsKey(resolvedLegacyKeyId)) {
            throw new IllegalArgumentException("legacy-key-id 在密钥环中不存在: " + resolvedLegacyKeyId);
        }
        this.currentKeyId = currentKeyId;
        this.legacyKeyId = resolvedLegacyKeyId;
        this.keys = Map.copyOf(parsed);
    }

    @Override
    public String currentKeyId() {
        return currentKeyId;
    }

    @Override
    public SecretKeySpec getKey(String keyId) {
        return keys.get(keyId);
    }

    @Override
    public String legacyKeyId() {
        return legacyKeyId;
    }

    public static SecretKeySpec parseAesKey(String value) {
        if (value == null) {
            throw new IllegalArgumentException("AES 密钥不能为空");
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length != 16 && bytes.length != 24 && bytes.length != 32) {
            throw new IllegalArgumentException("AES 密钥必须是 16/24/32 UTF-8 字节");
        }
        return new SecretKeySpec(bytes, "AES");
    }

    public static void validateKeyId(String keyId) {
        if (keyId == null || !KEY_ID_PATTERN.matcher(keyId).matches()) {
            throw new IllegalArgumentException("AES key-id 仅允许 1-64 位字母、数字、点、下划线和连字符");
        }
    }
}
