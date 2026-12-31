package com.dashboard.api.controller;

import com.dashboard.api.events.AppRegistry;
import com.dashboard.api.events.EventRef;
import com.dashboard.api.ingest.BigQuerySchemaProvisioner;
import com.dashboard.api.notify.DiscordNotifier;
import com.dashboard.api.security.AuthenticatedClient;
import com.dashboard.api.security.DynamicKeyStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin control-plane endpoints for dynamic app onboarding, event-catalog updates, and API key
 * issuance/rotation. Requires an owner/cross-app credential ({@code readAll == true}).
 */
@RestController
@RequestMapping("/api/v1/admin/apps")
public class AdminAppsController {

    public record UpsertAppRequest(
            String id,
            Map<String, List<String>> events,
            boolean hasReadback,
            List<String> readbackReports
    ) {
    }

    public record AppView(
            String id,
            Map<String, List<String>> events,
            boolean hasReadback,
            List<String> readbackReports,
            List<DynamicKeyStore.KeySummary> activeKeys
    ) {
    }

    private final AppRegistry appRegistry;
    private final DynamicKeyStore keyStore;
    private final BigQuerySchemaProvisioner provisioner;
    private final ObjectProvider<DiscordNotifier> discordProvider;

    public AdminAppsController(AppRegistry appRegistry,
                               DynamicKeyStore keyStore,
                               BigQuerySchemaProvisioner provisioner,
                               ObjectProvider<DiscordNotifier> discordProvider) {
        this.appRegistry = appRegistry;
        this.keyStore = keyStore;
        this.provisioner = provisioner;
        this.discordProvider = discordProvider;
    }

    @GetMapping
    public Map<String, Object> list(@AuthenticationPrincipal AuthenticatedClient client) {
        requireAdmin(client);
        List<AppView> views = appRegistry.apps().stream()
                .map(app -> toView(app, keyStore.activeKeysForApp(app.id())))
                .toList();
        return Map.of("apps", views);
    }

    @PostMapping
    public Map<String, Object> create(@AuthenticationPrincipal AuthenticatedClient client,
                                      @RequestBody UpsertAppRequest req) {
        requireAdmin(client);
        if (req == null || req.id() == null || req.id().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "App 'id' is required");
        }
        AppRegistry.AppDefinition def;
        try {
            def = appRegistry.upsertDynamicApp(req.id(), req.events(), req.hasReadback(), req.readbackReports());
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        DynamicKeyStore.IssuedKey issued = keyStore.issueKey(def.id());
        provisioner.provisionSync();

        DiscordNotifier discord = discordProvider.getIfAvailable();
        if (discord != null) {
            discord.notifyAdminAction(
                    "🚀 New App Onboarded",
                    "Registered `" + def.id() + "` and issued a new API key.",
                    DiscordNotifier.COLOR_GREEN,
                    List.of(
                            DiscordNotifier.embedField("App ID", def.id(), true),
                            DiscordNotifier.embedField("Key Prefix", issued.prefix(), true),
                            DiscordNotifier.embedField("Executed By", client.name(), true),
                            DiscordNotifier.embedField("Domains", String.join(", ", def.eventsByDomain().keySet()), false)
                    )
            );
        }

        return Map.of(
                "app", toView(def, keyStore.activeKeysForApp(def.id())),
                "apiKey", issued.plaintextToken(),
                "keyPrefix", issued.prefix()
        );
    }

    @PatchMapping("/{id}")
    public Map<String, Object> update(@AuthenticationPrincipal AuthenticatedClient client,
                                      @PathVariable String id,
                                      @RequestBody UpsertAppRequest req) {
        requireAdmin(client);
        AppRegistry.AppDefinition def;
        try {
            def = appRegistry.upsertDynamicApp(
                    id,
                    req != null ? req.events() : Map.of(),
                    req != null && req.hasReadback(),
                    req != null ? req.readbackReports() : List.of()
            );
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        provisioner.provisionSync();

        DiscordNotifier discord = discordProvider.getIfAvailable();
        if (discord != null) {
            discord.notifyAdminAction(
                    "🛠️ App Updated",
                    "Updated event catalog or readback config for `" + def.id() + "`.",
                    DiscordNotifier.COLOR_AMBER,
                    List.of(
                            DiscordNotifier.embedField("App ID", def.id(), true),
                            DiscordNotifier.embedField("Executed By", client.name(), true),
                            DiscordNotifier.embedField("Domains", String.join(", ", def.eventsByDomain().keySet()), false)
                    )
            );
        }

        return Map.of("app", toView(def, keyStore.activeKeysForApp(def.id())));
    }

    @PostMapping("/{id}/rotate-key")
    public Map<String, Object> rotateKey(@AuthenticationPrincipal AuthenticatedClient client,
                                         @PathVariable String id) {
        requireAdmin(client);
        var resolved = appRegistry.resolveApp(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "App not found: " + id));
        keyStore.revokeKeysForApp(resolved.appId());
        DynamicKeyStore.IssuedKey issued = keyStore.issueKey(resolved.appId());

        DiscordNotifier discord = discordProvider.getIfAvailable();
        if (discord != null) {
            discord.notifyAdminAction(
                    "🔑 API Key Rotated",
                    "Previous API keys for `" + resolved.appId() + "` were revoked and a new key was issued.",
                    DiscordNotifier.COLOR_RED,
                    List.of(
                            DiscordNotifier.embedField("App ID", resolved.appId(), true),
                            DiscordNotifier.embedField("New Prefix", issued.prefix(), true),
                            DiscordNotifier.embedField("Executed By", client.name(), true)
                    )
            );
        }

        return Map.of(
                "appId", resolved.appId(),
                "apiKey", issued.plaintextToken(),
                "keyPrefix", issued.prefix()
        );
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@AuthenticationPrincipal AuthenticatedClient client,
                                      @PathVariable String id) {
        requireAdmin(client);
        boolean removed = appRegistry.deleteDynamicApp(id);
        if (!removed) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "App not found: " + id);
        }
        keyStore.revokeKeysForApp(id.trim().toLowerCase());
        provisioner.provisionSync();

        DiscordNotifier discord = discordProvider.getIfAvailable();
        if (discord != null) {
            discord.notifyAdminAction(
                    "🗑️ App Removed",
                    "Removed `" + id + "` and revoked its API keys.",
                    DiscordNotifier.COLOR_RED,
                    List.of(
                            DiscordNotifier.embedField("App ID", id, true),
                            DiscordNotifier.embedField("Executed By", client.name(), true)
                    )
            );
        }
        return Map.of("ok", true, "id", id);
    }

    private static void requireAdmin(AuthenticatedClient client) {
        if (client == null || !client.crossAppRead()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admin credential required");
        }
    }

    private static AppView toView(AppRegistry.AppDefinition def, List<DynamicKeyStore.KeySummary> keys) {
        Map<String, List<String>> events = new LinkedHashMap<>();
        for (Map.Entry<String, List<EventRef>> e : def.eventsByDomain().entrySet()) {
            events.put(e.getKey(), e.getValue().stream().map(EventRef::name).toList());
        }
        return new AppView(def.id(), events, def.hasReadback(), def.readbackReports(), keys);
    }
}
