package com.dashboard.api.controller;

import com.dashboard.api.notify.DiscordNotifier;
import com.dashboard.api.security.AppEncryptionStore;
import com.dashboard.api.security.AuthenticatedClient;
import com.dashboard.api.security.DashboardUserStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * Admin control-plane endpoints for Firestore-backed dashboard users/roles
 * (`monolith_users`) and envelope-wrapped per-app encryption keys (`monolith_encryption`).
 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminAccessController {

    public record UpsertUserRequest(String email, String scope, String role) {
    }

    public record AddEncryptionKeyRequest(String label, String wrappedSecret, String hkdfSalt, String hkdfInfo) {
    }

    private final DashboardUserStore userStore;
    private final AppEncryptionStore encryptionStore;
    private final ObjectProvider<DiscordNotifier> discordProvider;

    public AdminAccessController(DashboardUserStore userStore,
                                 AppEncryptionStore encryptionStore,
                                 ObjectProvider<DiscordNotifier> discordProvider) {
        this.userStore = userStore;
        this.encryptionStore = encryptionStore;
        this.discordProvider = discordProvider;
    }

    @GetMapping("/users")
    public Map<String, Object> listUsers(@AuthenticationPrincipal AuthenticatedClient client) {
        requireAdmin(client);
        return Map.of("users", userStore.list());
    }

    @GetMapping("/users/resolve")
    public Map<String, Object> resolveUser(@AuthenticationPrincipal AuthenticatedClient client,
                                           @RequestParam String email) {
        requireAdmin(client);
        var user = userStore.findByEmail(email);
        return user.<Map<String, Object>>map(u -> Map.of("found", true, "user", u))
                .orElseGet(() -> Map.of("found", false));
    }

    @PostMapping("/users")
    public Map<String, Object> upsertUser(@AuthenticationPrincipal AuthenticatedClient client,
                                          @RequestBody UpsertUserRequest req) {
        requireAdmin(client);
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Body required");
        DashboardUserStore.DashboardUser saved;
        try {
            saved = userStore.upsert(req.email(), req.scope(), req.role());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        DiscordNotifier discord = discordProvider.getIfAvailable();
        if (discord != null) {
            discord.notifyAdminAction(
                    "👤 Dashboard User Updated",
                    "Assigned `" + saved.email() + "` to `" + saved.scope() + "` as `" + saved.role() + "`.",
                    DiscordNotifier.COLOR_GREEN,
                    List.of(
                            DiscordNotifier.embedField("User", saved.email(), true),
                            DiscordNotifier.embedField("Scope", saved.scope(), true),
                            DiscordNotifier.embedField("Role", saved.role(), true)
                    )
            );
        }
        return Map.of("user", saved);
    }

    @DeleteMapping("/users")
    public Map<String, Object> deleteUser(@AuthenticationPrincipal AuthenticatedClient client,
                                          @RequestParam String email) {
        requireAdmin(client);
        userStore.delete(email);
        DiscordNotifier discord = discordProvider.getIfAvailable();
        if (discord != null) {
            discord.notifyAdminAction(
                    "⛔ Dashboard User Removed",
                    "Revoked dashboard access for `" + email + "`.",
                    DiscordNotifier.COLOR_RED,
                    List.of(
                            DiscordNotifier.embedField("User", email, true),
                            DiscordNotifier.embedField("Executed By", client.name(), true)
                    )
            );
        }
        return Map.of("ok", true);
    }

    @GetMapping("/apps/encryption")
    public Map<String, Object> listEncryption(@AuthenticationPrincipal AuthenticatedClient client) {
        requireAdmin(client);
        return Map.of("encryption", encryptionStore.listAll());
    }

    @PostMapping("/apps/{id}/encryption")
    public Map<String, Object> addEncryptionKey(@AuthenticationPrincipal AuthenticatedClient client,
                                                @PathVariable String id,
                                                @RequestBody AddEncryptionKeyRequest req) {
        requireAdmin(client);
        if (req == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Body required");
        AppEncryptionStore.AppEncryption saved;
        try {
            saved = encryptionStore.addWrappedKey(id, req.label(), req.wrappedSecret(), req.hkdfSalt(), req.hkdfInfo());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        DiscordNotifier discord = discordProvider.getIfAvailable();
        if (discord != null) {
            discord.notifyAdminAction(
                    "🔐 App Encryption Key Added",
                    "Added wrapped `" + (req.label() == null ? "prd" : req.label()) + "` key for `" + saved.appId() + "`.",
                    DiscordNotifier.COLOR_AMBER,
                    List.of(
                            DiscordNotifier.embedField("App ID", saved.appId(), true),
                            DiscordNotifier.embedField("Total Keys", String.valueOf(saved.wrappedKeys().size()), true)
                    )
            );
        }
        return Map.of("encryption", saved);
    }

    @DeleteMapping("/apps/{id}/encryption/{keyId}")
    public Map<String, Object> deleteEncryptionKey(@AuthenticationPrincipal AuthenticatedClient client,
                                                   @PathVariable String id,
                                                   @PathVariable String keyId) {
        requireAdmin(client);
        encryptionStore.removeWrappedKey(id, keyId);
        return Map.of("ok", true);
    }

    private static void requireAdmin(AuthenticatedClient client) {
        if (client == null || !client.crossAppRead()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admin credential required");
        }
    }
}
