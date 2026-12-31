package com.dashboard.api.security;

import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Firestore-backed store (`monolith_encryption`) for per-app envelope-wrapped encryption keys.
 * Secrets are already AES-256-GCM wrapped by Monolith-Dashboard using MONOLITH_MASTER_KEK
 * before being sent here, so plaintext app encryption keys are never stored in Firestore.
 */
@Component
public class AppEncryptionStore {

    private static final Logger log = LoggerFactory.getLogger(AppEncryptionStore.class);
    private static final String COLLECTION = "monolith_encryption";
    private static final long CACHE_TTL_MS = 60_000L;

    public record WrappedKey(String id, String label, String wrappedSecret, String createdAt) {
    }

    public record AppEncryption(String appId, String hkdfSalt, String hkdfInfo, List<WrappedKey> wrappedKeys) {
    }

    private final ObjectProvider<Firestore> firestoreProvider;
    private final boolean firestoreEnabled;
    private final Map<String, AppEncryption> localFallback = new ConcurrentHashMap<>();
    private volatile Map<String, AppEncryption> cached = Map.of();
    private volatile long cacheLoadedAt = 0L;

    public AppEncryptionStore(ObjectProvider<Firestore> firestoreProvider,
                              @Value("${monolith.firestore-enabled:true}") boolean firestoreEnabled) {
        this.firestoreProvider = firestoreProvider;
        this.firestoreEnabled = firestoreEnabled;
    }

    public Map<String, AppEncryption> listAll() {
        return allConfigs();
    }

    public synchronized AppEncryption addWrappedKey(String rawAppId,
                                                    String label,
                                                    String wrappedSecret,
                                                    String hkdfSalt,
                                                    String hkdfInfo) {
        String appId = rawAppId == null ? "" : rawAppId.trim().toLowerCase(Locale.ROOT);
        if (appId.isBlank()) throw new IllegalArgumentException("appId is required");
        if (wrappedSecret == null || wrappedSecret.isBlank()) {
            throw new IllegalArgumentException("wrappedSecret is required");
        }

        AppEncryption existing = allConfigs().get(appId);
        List<WrappedKey> nextKeys = new ArrayList<>();
        nextKeys.add(new WrappedKey(
                UUID.randomUUID().toString(),
                label == null || label.isBlank() ? "prd" : label.trim(),
                wrappedSecret.trim(),
                Instant.now().toString()
        ));
        if (existing != null && existing.wrappedKeys() != null) {
            nextKeys.addAll(existing.wrappedKeys());
        }

        String nextSalt = hkdfSalt != null && !hkdfSalt.isBlank()
                ? hkdfSalt.trim()
                : (existing != null ? existing.hkdfSalt() : null);
        String nextInfo = hkdfInfo != null && !hkdfInfo.isBlank()
                ? hkdfInfo.trim()
                : (existing != null ? existing.hkdfInfo() : null);

        AppEncryption updated = new AppEncryption(appId, nextSalt, nextInfo, List.copyOf(nextKeys));
        if (!persist(updated)) {
            localFallback.put(appId, updated);
        }
        cacheLoadedAt = 0L;
        return updated;
    }

    public synchronized void removeWrappedKey(String rawAppId, String keyId) {
        if (rawAppId == null || keyId == null) return;
        String appId = rawAppId.trim().toLowerCase(Locale.ROOT);
        AppEncryption existing = allConfigs().get(appId);
        if (existing == null) return;

        List<WrappedKey> filtered = existing.wrappedKeys().stream()
                .filter(k -> !k.id().equals(keyId))
                .toList();
        AppEncryption updated = new AppEncryption(appId, existing.hkdfSalt(), existing.hkdfInfo(), filtered);
        if (!persist(updated)) {
            localFallback.put(appId, updated);
        }
        cacheLoadedAt = 0L;
    }

    private boolean persist(AppEncryption cfg) {
        Firestore fs = firestore();
        if (fs == null) return false;
        try {
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("appId", cfg.appId());
            if (cfg.hkdfSalt() != null) doc.put("hkdfSalt", cfg.hkdfSalt());
            if (cfg.hkdfInfo() != null) doc.put("hkdfInfo", cfg.hkdfInfo());
            List<Map<String, Object>> keyList = new ArrayList<>();
            for (WrappedKey wk : cfg.wrappedKeys()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", wk.id());
                m.put("label", wk.label());
                m.put("wrappedSecret", wk.wrappedSecret());
                m.put("createdAt", wk.createdAt());
                keyList.add(m);
            }
            doc.put("wrappedKeys", keyList);
            fs.collection(COLLECTION).document(cfg.appId()).set(doc).get();
            return true;
        } catch (Exception e) {
            log.warn("[Encryption] Failed to persist keys for '{}' to Firestore: {}", cfg.appId(), e.getMessage());
            return false;
        }
    }

    private Map<String, AppEncryption> allConfigs() {
        long now = System.currentTimeMillis();
        if (cacheLoadedAt > 0L && now - cacheLoadedAt < CACHE_TTL_MS) {
            return cached;
        }
        Firestore fs = firestore();
        if (fs == null) {
            cached = Map.copyOf(localFallback);
            cacheLoadedAt = now;
            return cached;
        }
        Map<String, AppEncryption> merged = new LinkedHashMap<>();
        try {
            List<QueryDocumentSnapshot> docs = fs.collection(COLLECTION).get().get().getDocuments();
            for (QueryDocumentSnapshot doc : docs) {
                String appId = doc.getString("appId");
                if (appId == null || appId.isBlank()) appId = doc.getId();
                List<WrappedKey> keys = new ArrayList<>();
                Object rawKeys = doc.get("wrappedKeys");
                if (rawKeys instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> m) {
                            keys.add(new WrappedKey(
                                    String.valueOf(m.get("id")),
                                    String.valueOf(m.get("label")),
                                    String.valueOf(m.get("wrappedSecret")),
                                    m.get("createdAt") != null ? String.valueOf(m.get("createdAt")) : ""
                            ));
                        }
                    }
                }
                merged.put(appId.toLowerCase(Locale.ROOT), new AppEncryption(
                        appId.toLowerCase(Locale.ROOT),
                        doc.getString("hkdfSalt"),
                        doc.getString("hkdfInfo"),
                        List.copyOf(keys)
                ));
            }
        } catch (Exception e) {
            log.debug("[Encryption] Firestore load skipped: {}", e.getMessage());
            merged.putAll(localFallback);
        }
        cached = Map.copyOf(merged);
        cacheLoadedAt = now;
        return cached;
    }

    private Firestore firestore() {
        if (!firestoreEnabled) return null;
        try {
            return firestoreProvider.getIfAvailable();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
