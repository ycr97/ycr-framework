package com.ycr.framework.encrypt.handler;

import com.ycr.framework.encrypt.key.KeyProvider;
import com.ycr.framework.encrypt.key.StaticKeyProvider;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/**
 * AES-GCM 版本化 envelope 加解密处理器。
 *
 * <p>新密文格式：{@code ycr:v1:aes-gcm:key-id:base64url(nonce):base64url(ciphertext+tag)}。
 * 通过 {@link KeyProvider} 获取密钥，支持静态配置密钥环及外部 KMS/Vault 动态轮换；
 * 密钥不可用时始终 fail-closed。历史无前缀十六进制密文按 AES-CBC + IV 前缀只读兼容。</p>
 *
 * @author ycr
 */
public class AesEncryptHandler implements EncryptHandler {

    private static final String ENVELOPE_PREFIX = "ycr:v1:aes-gcm:";
    private static final int GCM_NONCE_LENGTH = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int LEGACY_IV_LENGTH = 16;

    private final KeyProvider keyProvider;
    private final SecureRandom random = new SecureRandom();

    public AesEncryptHandler(String key) {
        this("default", Map.of("default", key), "default");
    }

    public AesEncryptHandler(String currentKeyId, Map<String, String> keys, String legacyKeyId) {
        this(new StaticKeyProvider(currentKeyId, keys, legacyKeyId));
    }

    public AesEncryptHandler(KeyProvider keyProvider) {
        this.keyProvider = Objects.requireNonNull(keyProvider, "KeyProvider 不能为空");
    }

    @Override
    public String encrypt(String plainText) {
        if (plainText == null) {
            return null;
        }
        String keyId = keyProvider.currentKeyId();
        StaticKeyProvider.validateKeyId(keyId);
        SecretKeySpec key = keyProvider.getKey(keyId);
        if (key == null) {
            throw new IllegalStateException("当前加密 key-id 对应密钥不可用: " + keyId);
        }
        String header = ENVELOPE_PREFIX + keyId;
        byte[] nonce = new byte[GCM_NONCE_LENGTH];
        random.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(header.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            return header + ":" + encoder.encodeToString(nonce) + ":" + encoder.encodeToString(encrypted);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("AES-GCM 加密失败", exception);
        }
    }

    @Override
    public String decrypt(String cipherText) {
        if (cipherText == null) {
            return null;
        }
        if (cipherText.startsWith("ycr:")) {
            return decryptEnvelope(cipherText);
        }
        return decryptLegacyCbc(cipherText);
    }

    private String decryptEnvelope(String cipherText) {
        String[] parts = cipherText.split(":", -1);
        if (parts.length != 6 || !"ycr".equals(parts[0]) || !"v1".equals(parts[1])
                || !"aes-gcm".equals(parts[2])) {
            throw new IllegalArgumentException("不支持或损坏的加密 envelope");
        }
        String keyId = parts[3];
        SecretKeySpec key = keyProvider.getKey(keyId);
        if (key == null) {
            throw new IllegalArgumentException("密文引用了未知 key-id: " + keyId);
        }
        String header = ENVELOPE_PREFIX + keyId;
        try {
            Base64.Decoder decoder = Base64.getUrlDecoder();
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            byte[] nonce = decoder.decode(parts[4]);
            byte[] encrypted = decoder.decode(parts[5]);
            if (!parts[4].equals(encoder.encodeToString(nonce))
                    || !parts[5].equals(encoder.encodeToString(encrypted))) {
                throw new IllegalArgumentException("AES-GCM envelope 包含非规范 Base64URL 编码");
            }
            if (nonce.length != GCM_NONCE_LENGTH) {
                throw new IllegalArgumentException("AES-GCM nonce 长度非法");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(header.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw new IllegalArgumentException("AES-GCM 密文校验或解密失败", exception);
        }
    }

    private String decryptLegacyCbc(String cipherText) {
        String legacyKeyId = keyProvider.legacyKeyId();
        SecretKeySpec legacyKey = legacyKeyId == null ? null : keyProvider.getKey(legacyKeyId);
        if (legacyKey == null) {
            throw new IllegalArgumentException("历史密文解密密钥不可用");
        }
        try {
            byte[] bytes = HexFormat.of().parseHex(cipherText);
            if (bytes.length <= LEGACY_IV_LENGTH) {
                throw new IllegalArgumentException("历史 AES-CBC 密文长度非法");
            }
            byte[] iv = new byte[LEGACY_IV_LENGTH];
            byte[] encrypted = new byte[bytes.length - LEGACY_IV_LENGTH];
            System.arraycopy(bytes, 0, iv, 0, LEGACY_IV_LENGTH);
            System.arraycopy(bytes, LEGACY_IV_LENGTH, encrypted, 0, encrypted.length);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, legacyKey, new IvParameterSpec(iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw new IllegalArgumentException("历史 AES-CBC 密文解密失败", exception);
        }
    }
}
