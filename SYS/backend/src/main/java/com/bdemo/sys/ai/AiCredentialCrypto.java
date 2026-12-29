package com.bdemo.sys.ai;

import com.bdemo.sys.common.BizException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * AES-256-GCM 密钥加解密器（KEK 来自 K8s Secret 注入的 SYS_AI_MASTER_KEY）。
 * - 严格 Fail-Closed：未配置有效 32 字节主密钥时拒绝加解密非空 API Key（返回 503），绝不降级为明文或写死密钥；
 * - 每次加密生成全新 12 字节随机 IV，并通过 AAD 绑定作用域，防止跨作用域密文移植；
 * - 任何异常均不回显明文密钥。
 */
@Component
public class AiCredentialCrypto {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RNG = new SecureRandom();

    public record EncryptedKey(String ciphertextBase64, String ivBase64, String last4, String masked) {}

    private final byte[] masterKey;

    public AiCredentialCrypto(@Value("${sys.ai.master-key:${SYS_AI_MASTER_KEY:}}") String rawMasterKey) {
        this.masterKey = decodeMasterKey(rawMasterKey);
    }

    public boolean isMasterKeyReady() {
        return masterKey != null && masterKey.length == 32;
    }

    public EncryptedKey encrypt(String plaintext, String scopeAad) {
        if (plaintext == null || plaintext.isBlank()) {
            throw BizException.badRequest("API 密钥不能为空");
        }
        String trimmed = plaintext.trim();
        if (trimmed.length() > 512) {
            throw BizException.badRequest("API 密钥长度不能超过 512 字符");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (Character.isWhitespace(ch) || ch < 0x21 || ch == 0x7F) {
                throw BizException.badRequest("API 密钥不能包含空白或控制字符");
            }
        }
        requireMasterKey();
        try {
            byte[] iv = new byte[IV_BYTES];
            RNG.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(masterKey, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            if (scopeAad != null && !scopeAad.isEmpty()) {
                cipher.updateAAD(("bpoc-sys-ai-cred:" + scopeAad).getBytes(StandardCharsets.UTF_8));
            }
            byte[] ct = cipher.doFinal(trimmed.getBytes(StandardCharsets.UTF_8));
            return new EncryptedKey(
                    Base64.getEncoder().encodeToString(ct),
                    Base64.getEncoder().encodeToString(iv),
                    extractLast4(trimmed),
                    maskKey(trimmed));
        } catch (ResponseStatusException | BizException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "AI 密钥加密失败");
        }
    }

    public String decrypt(String ciphertextBase64, String ivBase64, String scopeAad) {
        if (ciphertextBase64 == null || ciphertextBase64.isBlank()) {
            return "";
        }
        if (ivBase64 == null || ivBase64.isBlank()) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "AI 密钥密文缺少 IV 参数");
        }
        requireMasterKey();
        try {
            byte[] ct = Base64.getDecoder().decode(ciphertextBase64.trim());
            byte[] iv = Base64.getDecoder().decode(ivBase64.trim());
            if (iv.length != IV_BYTES) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "AI 密钥 IV 长度无效");
            }
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(masterKey, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            if (scopeAad != null && !scopeAad.isEmpty()) {
                cipher.updateAAD(("bpoc-sys-ai-cred:" + scopeAad).getBytes(StandardCharsets.UTF_8));
            }
            byte[] plain = cipher.doFinal(ct);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (ResponseStatusException | BizException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "AI 密钥解密失败（请核对 SYS_AI_MASTER_KEY）");
        }
    }

    public static String extractLast4(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        if (t.length() <= 4) return t.length() <= 2 ? "" : t.substring(t.length() - 2);
        return t.substring(t.length() - 4);
    }

    public static String maskKey(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        if (t.length() < 4) return "****";
        if (t.length() < 8) return "****" + t.substring(t.length() - 2);
        String prefix = t.startsWith("sk-") ? "sk-" : t.substring(0, 2);
        return prefix + "****" + t.substring(t.length() - 4);
    }

    private void requireMasterKey() {
        if (!isMasterKeyReady()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI 密钥主加密密钥（SYS_AI_MASTER_KEY）尚未配置，请联系运维在 K8s Secret/sys-runtime 注入 32 字节主密钥");
        }
    }

    private static byte[] decodeMasterKey(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        // 支持 64 位十六进制（32 字节）
        if (trimmed.matches("^[0-9a-fA-F]{64}$")) {
            byte[] out = new byte[32];
            for (int i = 0; i < 32; i++) {
                out[i] = (byte) Integer.parseInt(trimmed.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        }
        // 标准 Base64（32 字节，推荐）
        try {
            byte[] b = Base64.getDecoder().decode(trimmed);
            if (b.length == 32) return b;
        } catch (IllegalArgumentException ignored) {
        }
        try {
            byte[] b = Base64.getUrlDecoder().decode(trimmed);
            if (b.length == 32) return b;
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }
}
