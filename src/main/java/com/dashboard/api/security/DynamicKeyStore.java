package com.dashboard.api.security;

import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stores and verifies dynamically issued per-app API keys (`mono_k1_...`).
 * Keys are stored as SHA-256 hashes in Firestore (`monolith_keys`) with an in-memory cache
 * (60s TTL) and a graceful in-memory fallback when Firestore is unavailable in local dev/tests.
 */
@Component
public class DynamicKeyStore {

    private static final Logger log = LoggerFactory.getLogger(DynamicKeyStore.class);
    private static final String COLLECTION = "monolith_keys";
    private static final long CACHE_TTL_MS = 60_000L;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record IssuedKey(String keyId, String appId, String prefix, String plaintextToken) {
    }

    public record KeySummary(String keyId, String appId, String prefix, String createdAt) {
    }

    private record StoredKey(String keyId, String appId, String keyHash, String prefix, String createdAt, boolean revoked) {
    }

    private final ObjectProvider<Firestore> firestoreProvider;
    private final boolean firestoreEnabled;
    private final Map<String, StoredKey> localFallback = new ConcurrentHashMap<>();
    private volatile Map<String, StoredKey> cachedByHash = Map.of();
    private volatile long cacheLoadedAt = 0L;

    public DynamicKeyStore(ObjectProvider<Firestore> firestoreProvider,
                           @Value("${monolith.firestore-enabled:true}") boolean firestoreEnabled) {
        this.firestoreProvider = firestoreProvider;
        this.firestoreEnabled = firestoreEnabled;
    }

    public synchronized IssuedKey issueKey(String appId) {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        String token = "mono_k1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String keyHash = sha256(token);
        String keyId = UUID.randomUUID().toString();
        String prefix = token.substring(0, Math.min(14, token.length())) + "...";
        String now = Instant.now().toString();

        StoredKey record = new StoredKey(keyId, appId, keyHash, prefix, now, false);
        Firestore fs = firestore();
        if (fs != null) {
            try {
                Map<String, Object> doc = new HashMap<>();
                doc.put("keyId", keyId);
                doc.put("appId", appId);
                doc.put("keyHash", keyHash);
                doc.put("prefix", prefix);
                doc.put("createdAt", now);
                doc.put("revoked", false);
                fs.collection(COLLECTION).document(keyId).set(doc).get();
            } catch (Exception e) {
                log.warn("[Keys] Failed to persist key for '{}' to Firestore (kept in memory): {}", appId, e.getMessage());
                localFallback.put(keyHash, record);
            }
        } else {
            localFallback.put(keyHash, record);
        }

        invalidateCache();
        return new IssuedKey(keyId, appId, prefix, token);
    }

    public synchronized void revokeKeysForApp(String appId) {
        localFallback.replaceAll((hash, k) ->
                k.appId().equals(appId) ? new StoredKey(k.keyId(), k.appId(), k.keyHash(), k.prefix(), k.createdAt(), true) : k);

        Firestore fs = firestore();
        if (fs != null) {
            try {
                List<QueryDocumentSnapshot> docs = fs.collection(COLLECTION)
                        .whereEqualTo("appId", appId)
                        .whereEqualTo("revoked", false)
                        .get()
                        .get()
                        .getDocuments();
                if (!docs.isEmpty()) {
                    var batch = fs.batch();
                    for (DocumentSnapshot doc : docs) {
                        batch.update(doc.getReference(), "revoked", true);
                    }
                    batch.commit().get();
                }
            } catch (Exception e) {
                log.warn("[Keys] Failed to revoke Firestore keys for '{}': {}", appId, e.getMessage());
            }
        }
        invalidateCache();
    }

    public Optional<AuthenticatedClient> authenticate(String rawToken, List<String> registeredAppIds) {
        if (rawToken == null || !rawToken.startsWith("mono_k1_")) {
            return Optional.empty();
        }
        String hash = sha256(rawToken);
        StoredKey found = activeKeysByHash().get(hash);
        if (found == null || found.revoked()) {
            return Optional.empty();
        }
        if (!registeredAppIds.contains(found.appId())) {
            return Optional.empty();
        }
        return Optional.of(AuthenticatedClient.fromScope(found.appId(), found.appId(), registeredAppIds));
    }

    public List<KeySummary> activeKeysForApp(String appId) {
        List<KeySummary> out = new ArrayList<>();
        for (StoredKey k : activeKeysByHash().values()) {
            if (!k.revoked() && k.appId().equals(appId)) {
                out.add(new KeySummary(k.keyId(), k.appId(), k.prefix(), k.createdAt()));
            }
        }
        return out;
    }

    public void invalidateCache() {
        cacheLoadedAt = 0L;
    }

    private Map<String, StoredKey> activeKeysByHash() {
        long now = System.currentTimeMillis();
        if (cacheLoadedAt > 0L && now - cacheLoadedAt < CACHE_TTL_MS) {
            return cachedByHash;
        }
        Firestore fs = firestore();
        if (fs == null) {
            cachedByHash = Map.copyOf(localFallback);
            cacheLoadedAt = now;
            return cachedByHash;
        }
        Map<String, StoredKey> merged = new HashMap<>();
        try {
            List<QueryDocumentSnapshot> docs = fs.collection(COLLECTION)
                    .whereEqualTo("revoked", false)
                    .get()
                    .get()
                    .getDocuments();
            for (QueryDocumentSnapshot doc : docs) {
                String keyHash = doc.getString("keyHash");
                String appId = doc.getString("appId");
                if (keyHash != null && appId != null) {
                    merged.put(keyHash, new StoredKey(
                            doc.getId(),
                            appId,
                            keyHash,
                            doc.getString("prefix"),
                            doc.getString("createdAt"),
                            Boolean.TRUE.equals(doc.getBoolean("revoked"))
                    ));
                }
            }
        } catch (Exception e) {
            log.debug("[Keys] Firestore key refresh skipped: {}", e.getMessage());
            merged.putAll(localFallback);
        }
        cachedByHash = Map.copyOf(merged);
        cacheLoadedAt = now;
        return cachedByHash;
    }

    private Firestore firestore() {
        if (!firestoreEnabled) return null;
        try {
            return firestoreProvider.getIfAvailable();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String sha256(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
