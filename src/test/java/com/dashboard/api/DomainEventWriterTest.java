package com.dashboard.api;

import com.dashboard.api.config.AuditProperties;
import com.dashboard.api.events.DomainEventWriter;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.InsertAllRequest;
import com.google.cloud.bigquery.InsertAllResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DomainEventWriterTest {

    private static AuditProperties props(boolean enabled) {
        return new AuditProperties(32, 512, 4, 120, 300, enabled, "events", "US", 50, 200, 30, 30, 100_000_000L);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<BigQuery> providerOf(BigQuery bq) {
        ObjectProvider<BigQuery> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bq);
        return provider;
    }

    @Test
    void skipsWriteWhenBigQueryIsDisabled() {
        BigQuery bigQuery = mock(BigQuery.class);
        DomainEventWriter writer = new DomainEventWriter(providerOf(bigQuery), props(false));

        writer.write("continuum_home_expenses", "evt-1", Map.of("event_id", "evt-1"));

        verifyNoInteractions(bigQuery);
    }

    @Test
    void swallowsProviderExceptionWhenBigQueryIsUnavailable() {
        @SuppressWarnings("unchecked")
        ObjectProvider<BigQuery> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenThrow(new RuntimeException("no creds"));

        DomainEventWriter writer = new DomainEventWriter(provider, props(true));
        writer.write("continuum_home_expenses", "evt-1", Map.of("event_id", "evt-1"));
    }

    @Test
    void writesRowToBigQueryWhenEnabled() {
        BigQuery bigQuery = mock(BigQuery.class);
        InsertAllResponse response = mock(InsertAllResponse.class);
        when(response.hasErrors()).thenReturn(false);
        when(bigQuery.insertAll(any(InsertAllRequest.class))).thenReturn(response);

        DomainEventWriter writer = new DomainEventWriter(providerOf(bigQuery), props(true));
        writer.write("continuum_home_expenses", "evt-1", Map.of("event_id", "evt-1"));

        verify(bigQuery).insertAll(any(InsertAllRequest.class));
    }
}
