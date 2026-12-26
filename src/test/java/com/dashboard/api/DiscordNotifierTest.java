package com.dashboard.api;

import com.dashboard.api.notify.DiscordNotifier;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DiscordNotifierTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void skipsWhenWebhookUrlIsBlank() {
        DiscordNotifier notifier = new DiscordNotifier("  ");
        notifier.notifyDomainEvent("EXPENSE_CREATED", "continuum-home", "table", "production", "evt-1");
    }

    @Test
    void postsEmbedPayloadForEnvironmentsAndActivatesCircuitBreakerOn429() throws Exception {
        AtomicInteger statusToReturn = new AtomicInteger(204);
        List<String> bodies = new CopyOnWriteArrayList<>();

        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/webhook", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int code = statusToReturn.get();
            exchange.sendResponseHeaders(code, -1);
            exchange.close();
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/webhook";
        DiscordNotifier notifier = new DiscordNotifier(url);

        notifier.notifyDomainEvent("EXPENSE_CREATED", "continuum-home", "t1", "production", "e1");
        notifier.notifyDomainEvent("EXPENSE_CREATED", "continuum-home", "t1", "uat", "e2");
        notifier.notifyDomainEvent("EXPENSE_CREATED", "continuum-home", "t1", "local", "e3");

        assertThat(bodies).hasSize(3);
        assertThat(bodies.get(0)).contains("PRODUCTION").contains("Monolith Events");
        assertThat(bodies.get(1)).contains("[UAT]").contains("UAT ENVIRONMENT");
        assertThat(bodies.get(2)).contains("[TEST RUN]");

        // Trigger 429 rate-limit circuit breaker
        statusToReturn.set(429);
        notifier.notifyDomainEvent("EXPENSE_CREATED", "continuum-home", "t1", "production", "e4");
        assertThat(bodies).hasSize(4);

        // Subsequent call while muted should be skipped without hitting server
        statusToReturn.set(204);
        notifier.notifyDomainEvent("EXPENSE_CREATED", "continuum-home", "t1", "production", "e5");
        assertThat(bodies).hasSize(4);
    }
}
