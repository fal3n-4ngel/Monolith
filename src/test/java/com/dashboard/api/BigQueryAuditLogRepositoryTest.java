package com.dashboard.api;

import com.dashboard.api.config.AuditProperties;
import com.dashboard.api.dto.AuditLogEntry;
import com.dashboard.api.events.AppRef;
import com.dashboard.api.query.AuditBackendUnavailableException;
import com.dashboard.api.query.BigQueryAuditLogRepository;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryException;
import com.google.cloud.bigquery.FieldValue;
import com.google.cloud.bigquery.FieldValueList;
import com.google.cloud.bigquery.JobId;
import com.google.cloud.bigquery.QueryJobConfiguration;
import com.google.cloud.bigquery.TableResult;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BigQueryAuditLogRepositoryTest {

    private static AuditProperties props(boolean enabled, String location) {
        return new AuditProperties(32, 512, 4, 120, 300, enabled, "events", location, 50, 200, 30, 30, 50_000_000L);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<BigQuery> providerOf(BigQuery bq) {
        ObjectProvider<BigQuery> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bq);
        return provider;
    }

    private static BigQueryAuditLogRepository.Criteria sampleCriteria() {
        return new BigQueryAuditLogRepository.Criteria(
                Optional.of(new AppRef("continuum-home")),
                "user-1",
                "expenses",
                "EXPENSE_CREATED",
                Instant.parse("2026-06-01T00:00:00Z"),
                Instant.parse("2026-06-15T00:00:00Z"),
                25
        );
    }

    @Test
    void throwsUnavailableWhenDisabledOrMissingClient() {
        BigQueryAuditLogRepository disabled =
                new BigQueryAuditLogRepository(providerOf(mock(BigQuery.class)), props(false, "US"), "");
        assertThatThrownBy(() -> disabled.search(sampleCriteria()))
                .isInstanceOf(AuditBackendUnavailableException.class);

        BigQueryAuditLogRepository noClient =
                new BigQueryAuditLogRepository(providerOf(null), props(true, "US"), "");
        assertThatThrownBy(() -> noClient.search(sampleCriteria()))
                .isInstanceOf(AuditBackendUnavailableException.class);
    }

    @Test
    void executesParameterizedQueryAndMapsRows() throws Exception {
        BigQuery bq = mock(BigQuery.class);
        TableResult result = mock(TableResult.class);
        FieldValueList row = mockFieldRow();
        when(result.iterateAll()).thenReturn(List.of(row));
        when(bq.query(any(QueryJobConfiguration.class), any(JobId.class))).thenReturn(result);

        BigQueryAuditLogRepository repo =
                new BigQueryAuditLogRepository(providerOf(bq), props(true, "US"), "my-proj");

        List<AuditLogEntry> entries = repo.search(sampleCriteria());
        assertThat(entries).hasSize(1);
        AuditLogEntry entry = entries.get(0);
        assertThat(entry.domain()).isEqualTo("expenses");
        assertThat(entry.eventId()).isEqualTo("evt-1");
        assertThat(entry.itemCount()).isEqualTo(2L);
        assertThat(entry.payload().get("amount").asInt()).isEqualTo(500);

        ArgumentCaptor<QueryJobConfiguration> captor = ArgumentCaptor.forClass(QueryJobConfiguration.class);
        verify(bq).query(captor.capture(), any(JobId.class));
        assertThat(captor.getValue().getQuery()).contains("FROM `my-proj.events.all_events`");
        assertThat(captor.getValue().getNamedParameters()).containsKeys("sourceApp", "userId", "domain", "eventType", "fromTs", "beforeTs", "rowLimit");
        assertThat(captor.getValue().getMaximumBytesBilled()).isEqualTo(50_000_000L);
    }

    @Test
    void translatesBytesBilledExceededToBadRequestAndOtherErrorsToUnavailable() throws Exception {
        BigQuery bq = mock(BigQuery.class);
        when(bq.query(any(QueryJobConfiguration.class)))
                .thenThrow(new BigQueryException(400, "Query exceeded limit for bytes billed"))
                .thenThrow(new BigQueryException(500, "internal error"));

        BigQueryAuditLogRepository repo =
                new BigQueryAuditLogRepository(providerOf(bq), props(true, ""), "");

        assertThatThrownBy(() -> repo.search(sampleCriteria()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThatThrownBy(() -> repo.search(sampleCriteria()))
                .isInstanceOf(AuditBackendUnavailableException.class);
    }

    private static FieldValueList mockFieldRow() {
        FieldValueList row = mock(FieldValueList.class);
        mockStringField(row, "domain", "expenses");
        mockStringField(row, "event_id", "evt-1");
        mockStringField(row, "source_app", "continuum-home");
        mockStringField(row, "local_user_id", "user-1");
        mockStringField(row, "event_type", "EXPENSE_CREATED");
        mockStringField(row, "action", "CREATE");
        mockStringField(row, "entity_id", "exp-9");
        mockStringField(row, "payload_json", "{\"amount\":500}");

        FieldValue itemCount = mock(FieldValue.class);
        when(itemCount.isNull()).thenReturn(false);
        when(itemCount.getLongValue()).thenReturn(2L);
        when(row.get("item_count")).thenReturn(itemCount);

        FieldValue ts = mock(FieldValue.class);
        when(ts.isNull()).thenReturn(false);
        when(ts.getTimestampValue()).thenReturn(1_750_000_000_000_000L);
        when(row.get("occurred_at")).thenReturn(ts);
        when(row.get("received_at")).thenReturn(ts);
        return row;
    }

    private static void mockStringField(FieldValueList row, String name, String value) {
        FieldValue fv = mock(FieldValue.class);
        when(fv.isNull()).thenReturn(value == null);
        when(fv.getStringValue()).thenReturn(value);
        when(row.get(name)).thenReturn(fv);
    }
}
