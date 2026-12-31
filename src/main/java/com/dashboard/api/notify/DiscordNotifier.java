package com.dashboard.api.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Posts event notification embeds to Discord as a deployment heartbeat.
 * Operates asynchronously with a 60-second rate-limit backoff circuit breaker.
 */
@Component
public class DiscordNotifier {

    private static final Logger log = LoggerFactory.getLogger(DiscordNotifier.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_ATTEMPTS = 2;
    public static final int COLOR_GREEN = 0x22C55E;
    public static final int COLOR_AMBER = 0xF59E0B;
    public static final int COLOR_RED = 0xEF4444;
    private static final int COLOR_MUTED_GRAY = 0x6B7280;
    private static final String ON_CALL_ROLE_ID = "1586390499860947045";

    private final String webhookUrl;
    private final String adminWebhookUrl;
    private final String alertWebhookUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();

    public DiscordNotifier(String webhookUrl) {
        this(webhookUrl, "", "");
    }

    @Autowired
    public DiscordNotifier(@Value("${discord.webhook-url:}") String webhookUrl,
                           @Value("${discord.admin-url:}") String adminWebhookUrl,
                           @Value("${discord.alert-url:}") String alertWebhookUrl) {
        this.webhookUrl = webhookUrl == null ? "" : webhookUrl.trim();
        this.adminWebhookUrl = adminWebhookUrl == null ? "" : adminWebhookUrl.trim();
        this.alertWebhookUrl = alertWebhookUrl == null ? "" : alertWebhookUrl.trim();
        if (this.webhookUrl.isBlank()) {
            log.info("[Discord] No event webhook configured; event notifications are skipped.");
        }
        if (this.adminWebhookUrl.isBlank()) {
            log.info("[Discord] No admin webhook configured; admin notifications are skipped.");
        }
        if (this.alertWebhookUrl.isBlank()) {
            log.info("[Discord] No alert webhook configured; system alerts are skipped.");
        }
    }

    private volatile long eventMutedUntilMs = 0;
    private volatile long adminMutedUntilMs = 0;
    private volatile long alertMutedUntilMs = 0;

    /** Fire-and-forget event notification executed on a dedicated thread pool. */
    @Async("discordExecutor")
    public void notifyDomainEvent(String eventType, String sourceApp, String table, String environment, String eventId) {
        if (webhookUrl.isBlank()) return;
        try {
            sendWithBackoff(eventType, buildRequest(eventType, sourceApp, table, environment, eventId), Channel.EVENT);
        } catch (Exception e) {
            log.warn("[Discord] Could not build notification", e);
        }
    }

    /** Sends a Continuum-Admin-style embed to DISCORD_ADMIN_URL. */
    @Async("discordExecutor")
    public void notifyAdminAction(String title, String description, int color, List<Map<String, Object>> fields) {
        if (adminWebhookUrl.isBlank()) return;
        try {
            Map<String, Object> embed = new LinkedHashMap<>();
            embed.put("title", title);
            embed.put("color", color);
            if (description != null && !description.isBlank()) {
                embed.put("description", description);
            }
            if (fields != null && !fields.isEmpty()) {
                embed.put("fields", fields);
            }
            embed.put("timestamp", Instant.now().toString());
            embed.put("footer", Map.of("text", "Monolith Admin · Audit"));

            String body = MAPPER.writeValueAsString(Map.of(
                    "username", "Monolith Admin",
                    "embeds", List.of(embed)));
            sendWithBackoff(title, postJson(adminWebhookUrl, body), Channel.ADMIN);
        } catch (Exception e) {
            log.warn("[Discord] Could not build admin notification", e);
        }
    }

    /** Sends a Continuum-Alerts-style incident embed to DISCORD_ALERT_URL tagging @On-Call role. */
    @Async("discordExecutor")
    public void notifyAlert(String severity, String context, String message, String detail, String sourceApp) {
        if (alertWebhookUrl.isBlank()) return;
        try {
            Map<String, Object> embed = new LinkedHashMap<>();
            embed.put("title", "🚨 [" + severity + "] System Alert: " + context);
            embed.put("color", COLOR_RED);
            embed.put("timestamp", Instant.now().toString());
            embed.put("footer", Map.of("text", "Monolith System · " + severity + " Incident"));
            embed.put("fields", List.of(
                    field("Severity", severity, true),
                    field("Context", context, true),
                    field("Source App", sourceApp, true),
                    field("Message", "```\n" + truncate(message, 900) + "\n```", false),
                    field("Detail", "```\n" + truncate(detail, 900) + "\n```", false)
            ));

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("username", "Monolith Alerts");
            payload.put("content", "<@&" + ON_CALL_ROLE_ID + ">");
            payload.put("allowed_mentions", Map.of("roles", List.of(ON_CALL_ROLE_ID)));
            payload.put("embeds", List.of(embed));

            sendWithBackoff(context, postJson(alertWebhookUrl, MAPPER.writeValueAsString(payload)), Channel.ALERT);
        } catch (Exception e) {
            log.warn("[Discord] Could not build alert notification", e);
        }
    }

    public static Map<String, Object> embedField(String name, String value, boolean inline) {
        return field(name, value, inline);
    }

    private enum Channel { EVENT, ADMIN, ALERT }

    private void sendWithBackoff(String label, HttpRequest request, Channel channel) {
        long mutedUntil = switch (channel) {
            case EVENT -> eventMutedUntilMs;
            case ADMIN -> adminMutedUntilMs;
            case ALERT -> alertMutedUntilMs;
        };
        if (System.currentTimeMillis() < mutedUntil) {
            log.debug("[Discord] Notification skipped for {} — rate-limit circuit breaker active.", label);
            return;
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    log.info("[Discord] Notified {} (attempt {})", label, attempt);
                    return;
                } else if (response.statusCode() == 429) {
                    long until = System.currentTimeMillis() + 60_000;
                    switch (channel) {
                        case EVENT -> eventMutedUntilMs = until;
                        case ADMIN -> adminMutedUntilMs = until;
                        case ALERT -> alertMutedUntilMs = until;
                    }
                    log.warn("[Discord] Webhook rate-limited (429) for {}; muting {} for 60s", label, channel);
                    return;
                } else {
                    log.warn("[Discord] Webhook returned {} for {}", response.statusCode(), label);
                    return;
                }
            } catch (Exception e) {
                if (attempt < MAX_ATTEMPTS) {
                    log.warn("[Discord] Send failed for {} ({}); retrying", label, e.getMessage());
                }
            }
        }
    }

    private static HttpRequest postJson(String url, String body) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private static String truncate(String s, int max) {
        if (s == null || s.isBlank()) return "—";
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }

    private HttpRequest buildRequest(String eventType, String sourceApp, String table, String environment, String eventId)
            throws Exception {
        String envClean = environment == null ? "unknown" : environment.trim().toLowerCase();

        int color;
        String title;
        String statusText;
        String username;
        String description = null;

        if ("production".equalsIgnoreCase(envClean) || "prod".equalsIgnoreCase(envClean)) {
            color = COLOR_GREEN;
            title = "📥 " + eventType;
            statusText = "PRODUCTION";
            username = "Monolith Events";
        } else if ("uat".equalsIgnoreCase(envClean)) {
            color = COLOR_AMBER;
            title = "🚀 [UAT] " + eventType;
            statusText = "UAT";
            username = "Monolith Events [UAT]";
            description = "🚀 **UAT ENVIRONMENT** — Event emitted from UAT staging.";
        } else {
            color = COLOR_MUTED_GRAY;
            title = "🧪 [TEST RUN] " + eventType;
            statusText = "TEST RUN";
            username = "Monolith Events [TEST RUN]";
            description = "⚠️ **TEST RUN** — Event emitted from a local or test environment.";
        }

        Map<String, Object> embed = new LinkedHashMap<>();
        embed.put("title", title);
        embed.put("color", color);
        if (description != null) {
            embed.put("description", description);
        }
        embed.put("timestamp", Instant.now().toString());
        embed.put("fields", List.of(
                field("Source", sourceApp, true),
                field("Environment", environment == null ? "test/local" : environment, true),
                field("Status", statusText, true),
                field("Table", table, true),
                field("Event ID", eventId, false)));

        String body = MAPPER.writeValueAsString(Map.of(
                "username", username,
                "embeds", List.of(embed)));

        return HttpRequest.newBuilder(URI.create(webhookUrl))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private static Map<String, Object> field(String name, String value, boolean inline) {
        return Map.of("name", name, "value", value == null || value.isBlank() ? "—" : value, "inline", inline);
    }
}
