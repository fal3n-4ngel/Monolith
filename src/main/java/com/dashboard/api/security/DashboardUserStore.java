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
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Firestore-backed store (`monolith_users`) for dashboard user scopes and roles
 * (`viewer`, `elevated_viewer`, `admin`), eliminating local JSON files and `DASHBOARD_CLIENTS`.
 */
@Component
public class DashboardUserStore {

    private static final Logger log = LoggerFactory.getLogger(DashboardUserStore.class);
    private static final String COLLECTION = "monolith_users";
    private static final long CACHE_TTL_MS = 30_000L;

    public record DashboardUser(String email, String scope, String role, String updatedAt) {
    }

    private final ObjectProvider<Firestore> firestoreProvider;
    private final boolean firestoreEnabled;
    private final Map<String, DashboardUser> localFallback = new ConcurrentHashMap<>();
    private volatile Map<String, DashboardUser> cached = Map.of();
    private volatile long cacheLoadedAt = 0L;

    public DashboardUserStore(ObjectProvider<Firestore> firestoreProvider,
                              @Value("${monolith.firestore-enabled:true}") boolean firestoreEnabled) {
        this.firestoreProvider = firestoreProvider;
        this.firestoreEnabled = firestoreEnabled;
    }

    public List<DashboardUser> list() {
        return new ArrayList<>(allUsers().values());
    }

    public Optional<DashboardUser> findByEmail(String rawEmail) {
        if (rawEmail == null || rawEmail.isBlank()) return Optional.empty();
        return Optional.ofNullable(allUsers().get(rawEmail.trim().toLowerCase(Locale.ROOT)));
    }

    public synchronized DashboardUser upsert(String rawEmail, String rawScope, String rawRole) {
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        if (email.isBlank() || !email.contains("@")) {
            throw new IllegalArgumentException("Valid email is required");
        }
        String scope = rawScope == null || rawScope.isBlank() ? "all" : rawScope.trim().toLowerCase(Locale.ROOT);
        String role = normalizeRole(rawRole);
        String now = Instant.now().toString();

        DashboardUser user = new DashboardUser(email, scope, role, now);

        Firestore fs = firestore();
        if (fs != null) {
            try {
                Map<String, Object> doc = new LinkedHashMap<>();
                doc.put("email", email);
                doc.put("scope", scope);
                doc.put("role", role);
                doc.put("updatedAt", now);
                fs.collection(COLLECTION).document(email).set(doc).get();
            } catch (Exception e) {
                log.warn("[Users] Failed to persist '{}' to Firestore (kept in memory): {}", email, e.getMessage());
                localFallback.put(email, user);
            }
        } else {
            localFallback.put(email, user);
        }
        cacheLoadedAt = 0L;
        return user;
    }

    public synchronized void delete(String rawEmail) {
        if (rawEmail == null || rawEmail.isBlank()) return;
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);
        localFallback.remove(email);

        Firestore fs = firestore();
        if (fs != null) {
            try {
                fs.collection(COLLECTION).document(email).delete().get();
            } catch (Exception e) {
                log.warn("[Users] Failed to delete '{}' from Firestore: {}", email, e.getMessage());
            }
        }
        cacheLoadedAt = 0L;
    }

    private Map<String, DashboardUser> allUsers() {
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
        Map<String, DashboardUser> merged = new LinkedHashMap<>();
        try {
            List<QueryDocumentSnapshot> docs = fs.collection(COLLECTION).get().get().getDocuments();
            for (QueryDocumentSnapshot doc : docs) {
                String email = doc.getString("email");
                if (email == null || email.isBlank()) email = doc.getId();
                String scope = doc.getString("scope");
                String role = doc.getString("role");
                if (email != null && scope != null) {
                    String norm = email.trim().toLowerCase(Locale.ROOT);
                    merged.put(norm, new DashboardUser(
                            norm,
                            scope.trim(),
                            normalizeRole(role),
                            doc.getString("updatedAt")
                    ));
                }
            }
        } catch (Exception e) {
            log.debug("[Users] Firestore user load skipped: {}", e.getMessage());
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

    private static String normalizeRole(String raw) {
        if ("admin".equals(raw) || "elevated_viewer".equals(raw) || "viewer".equals(raw)) {
            return raw;
        }
        return "viewer";
    }
}
