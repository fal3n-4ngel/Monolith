package com.dashboard.api.events;

import com.dashboard.api.ingest.BigQueryInserts;
import com.dashboard.api.config.AuditProperties;
import com.dashboard.api.notify.DiscordNotifier;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.TableId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Writes domain events to their per-app, per-domain BigQuery table.
 *
 * <p>Every table this writes to shares one column set — {@code source_app}, {@code local_user_id},
 * {@code event_type}, {@code action}, {@code entity_id}, {@code item_count}, {@code occurred_at},
 * {@code received_at}, {@code payload}. That uniformity is the whole point: {@code all_events}
 * unions every domain table into one query shape regardless of which domain you start from, so
 * adding a fifth table (or a second app) never invents a new join.
 */
@Component
public class DomainEventWriter {

    private static final Logger log = LoggerFactory.getLogger(DomainEventWriter.class);

    private final ObjectProvider<BigQuery> bigQueryProvider;
    private final AuditProperties props;
    private final ObjectProvider<DiscordNotifier> discordProvider;

    public DomainEventWriter(ObjectProvider<BigQuery> bigQueryProvider, AuditProperties props) {
        this(bigQueryProvider, props, null);
    }

    @Autowired
    public DomainEventWriter(ObjectProvider<BigQuery> bigQueryProvider,
                             AuditProperties props,
                             ObjectProvider<DiscordNotifier> discordProvider) {
        this.bigQueryProvider = bigQueryProvider;
        this.props = props;
        this.discordProvider = discordProvider;
    }

    /**
     * Fire-and-forget, off the request thread: a domain event is a side record of something that
     * already happened and committed in the source app. Losing one must never be able to slow or
     * fail the caller.
     */
    @Async("bigqueryExecutor")
    public void write(String table, String eventId, Map<String, Object> row) {
        if (!props.bigqueryEnabled()) {
            return;
        }
        BigQuery bigQuery = bigQuery();
        if (bigQuery == null) {
            return;
        }
        // insertId = eventId: a retried postback lands once, not twice — which is also what
        // makes the connection retry inside insertOne safe.
        boolean ok = BigQueryInserts.insertOne(bigQuery, TableId.of(props.bigqueryDomainDataset(), table), eventId, row);
        if (!ok && discordProvider != null) {
            DiscordNotifier discord = discordProvider.getIfAvailable();
            if (discord != null) {
                Object src = row != null ? row.get("source_app") : null;
                discord.notifyAlert(
                        "SEV-1",
                        "BigQuery Domain Event Ingest",
                        "BigQuery insertAll failed or rejected row after retries.",
                        "table=" + table + " eventId=" + eventId,
                        src == null ? "unknown" : String.valueOf(src)
                );
            }
        }
    }

    /** Resolved lazily: the BigQuery bean is {@code @Lazy} so the app boots without credentials. */
    private BigQuery bigQuery() {
        try {
            return bigQueryProvider.getIfAvailable();
        } catch (RuntimeException e) {
            log.error("[DomainEvent] BigQuery client initialization failed", e);
            return null;
        }
    }
}
