package com.dashboard.api.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Transparently decrypts Continuum Home's AES-256-GCM ({@code v2:} HKDF-SHA-512 and
 * legacy {@code v1:}) audit {@code payload.encrypted} envelopes on read when the
 * corresponding environment encryption keys are configured.
 */
public final class PayloadDecryptor {

    private static final Logger log = LoggerFactory.getLogger(PayloadDecryptor.class);

    private static final String HKDF_SALT_V2 = "continuum-home-salt-v2";
    private static final String HKDF_INFO_V2 = "continuum-home-at-rest-aes256gcm-v2";
    private static final int IV_HEX_LEN = 24;
    private static final int TAG_HEX_LEN = 32;
    private static final int GCM_TAG_BITS = 128;

    private record DerivedKeyPair(byte[] v1Key, byte[] v2Key) {}

    private final List<DerivedKeyPair> prdKeys;
    private final List<DerivedKeyPair> uatKeys;
    private final Map<String, DerivedKeyPair> cache = new ConcurrentHashMap<>();

    public PayloadDecryptor() {
        this(
                System.getenv("CONTINUUM_ENCRYPTION_KEY"),
                System.getenv("CONTINUUM_ENCRYPTION_KEY_PREVIOUS"),
                System.getenv("CONTINUUM_UAT_ENCRYPTION_KEY"),
                System.getenv("CONTINUUM_UAT_ENCRYPTION_KEY_PREVIOUS")
        );
    }

    public PayloadDecryptor(String prdKey, String prdPrevKey, String uatKey, String uatPrevKey) {
        this.prdKeys = buildKeyList(prdKey, prdPrevKey);
        this.uatKeys = buildKeyList(uatKey, uatPrevKey);
    }

    public JsonNode decryptIfEncrypted(JsonNode node, ObjectMapper mapper) {
        if (!(node instanceof ObjectNode obj)) {
            return node;
        }
        JsonNode encNode = obj.get("encrypted");
        if (encNode == null || !encNode.isTextual()) {
            return node;
        }
        if (prdKeys.isEmpty() && uatKeys.isEmpty()) {
            return node;
        }

        String env = obj.hasNonNull("environment") ? obj.get("environment").asText() : "";
        boolean isUat = "uat".equalsIgnoreCase(env);
        List<DerivedKeyPair> ordered = new ArrayList<>();
        if (isUat) {
            ordered.addAll(uatKeys);
            ordered.addAll(prdKeys);
        } else {
            ordered.addAll(prdKeys);
            ordered.addAll(uatKeys);
        }

        String encryptedText = encNode.asText();
        String plaintext = tryDecrypt(encryptedText, ordered);
        if (plaintext == null) {
            return node;
        }

        try {
            JsonNode decrypted = mapper.readTree(plaintext);
            if (decrypted instanceof ObjectNode decObj) {
                if (!env.isEmpty() && !decObj.has("environment")) {
                    decObj.put("environment", env);
                }
                return decObj;
            }
            return decrypted;
        } catch (Exception e) {
            log.warn("[AuditLog] decrypted payload was not valid JSON: {}", e.getMessage());
            return node;
        }
    }

    private String tryDecrypt(String encryptedText, List<DerivedKeyPair> candidates) {
        if (encryptedText == null || encryptedText.isEmpty()) {
            return null;
        }

        String version = "legacy";
        String body = encryptedText;
        if (encryptedText.startsWith("v2:")) {
            version = "v2";
            body = encryptedText.substring(3);
        } else if (encryptedText.startsWith("v1:")) {
            version = "v1";
            body = encryptedText.substring(3);
        }

        String[] parts = body.split(":", -1);
        if (parts.length != 3) {
            return null;
        }
        String ivHex = parts[0];
        String tagHex = parts[1];
        String cipherHex = parts[2];
        if (ivHex.length() != IV_HEX_LEN || tagHex.length() != TAG_HEX_LEN || cipherHex.isEmpty()) {
            return null;
        }

        final byte[] iv;
        final byte[] tag;
        final byte[] cipherBytes;
        try {
            HexFormat hex = HexFormat.of();
            iv = hex.parseHex(ivHex);
            tag = hex.parseHex(tagHex);
            cipherBytes = hex.parseHex(cipherHex);
        } catch (IllegalArgumentException e) {
            return null;
        }

        byte[] combined = new byte[cipherBytes.length + tag.length];
        System.arraycopy(cipherBytes, 0, combined, 0, cipherBytes.length);
        System.arraycopy(tag, 0, combined, cipherBytes.length, tag.length);

        for (DerivedKeyPair pair : candidates) {
            byte[] key = "v2".equals(version) ? pair.v2Key() : pair.v1Key();
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
                byte[] plainBytes = cipher.doFinal(combined);
                return new String(plainBytes, StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                // Try next key candidate (e.g. rotation fallback or UAT/PRD key)
            }
        }
        return null;
    }

    private List<DerivedKeyPair> buildKeyList(String primary, String previous) {
        List<DerivedKeyPair> list = new ArrayList<>();
        addIfPresent(list, primary);
        addIfPresent(list, previous);
        return list;
    }

    private void addIfPresent(List<DerivedKeyPair> list, String secret) {
        if (secret == null || secret.isBlank()) {
            return;
        }
        String trimmed = secret.trim();
        list.add(cache.computeIfAbsent(trimmed, PayloadDecryptor::deriveKeyPair));
    }

    private static DerivedKeyPair deriveKeyPair(String secret) {
        try {
            byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
            byte[] v1Key = MessageDigest.getInstance("SHA-256").digest(secretBytes);

            // RFC 5869 HKDF-SHA-512 matching Node.js crypto.hkdfSync("sha512", secret, salt, info, 32)
            Mac extractMac = Mac.getInstance("HmacSHA512");
            extractMac.init(new SecretKeySpec(HKDF_SALT_V2.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            byte[] prk = extractMac.doFinal(secretBytes);

            Mac expandMac = Mac.getInstance("HmacSHA512");
            expandMac.init(new SecretKeySpec(prk, "HmacSHA512"));
            expandMac.update(HKDF_INFO_V2.getBytes(StandardCharsets.UTF_8));
            expandMac.update((byte) 0x01);
            byte[] okm = expandMac.doFinal();
            byte[] v2Key = new byte[32];
            System.arraycopy(okm, 0, v2Key, 0, 32);

            return new DerivedKeyPair(v1Key, v2Key);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to derive audit decryption key", e);
        }
    }
}
