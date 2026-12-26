package com.dashboard.api;

import com.dashboard.api.ingest.BigQueryInserts;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryError;
import com.google.cloud.bigquery.InsertAllRequest;
import com.google.cloud.bigquery.InsertAllResponse;
import com.google.cloud.bigquery.TableId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BigQueryInsertsTest {

    private static final TableId TABLE = TableId.of("events", "continuum_home_expenses");

    @Test
    void toJsonColumnHandlesNullEmptyValidAndUnserializableValues() {
        assertThat(BigQueryInserts.toJsonColumn(null)).isNull();
        assertThat(BigQueryInserts.toJsonColumn(Map.of())).isNull();
        assertThat(BigQueryInserts.toJsonColumn(Map.of("amount", 100))).isEqualTo("{\"amount\":100}");
        assertThat(BigQueryInserts.toJsonColumn(new Object())).isNull();
    }

    @Test
    void insertOneReturnsTrueWhenAccepted() {
        BigQuery bigQuery = mock(BigQuery.class);
        InsertAllResponse response = mock(InsertAllResponse.class);
        when(response.hasErrors()).thenReturn(false);
        when(bigQuery.insertAll(any(InsertAllRequest.class))).thenReturn(response);

        assertThat(BigQueryInserts.insertOne(bigQuery, TABLE, "evt-1", Map.of("k", "v"))).isTrue();
        verify(bigQuery, times(1)).insertAll(any(InsertAllRequest.class));
    }

    @Test
    void insertOneReturnsFalseWhenRowErrorsAreReturned() {
        BigQuery bigQuery = mock(BigQuery.class);
        InsertAllResponse response = mock(InsertAllResponse.class);
        when(response.hasErrors()).thenReturn(true);
        when(response.getInsertErrors()).thenReturn(Map.of(0L, List.of(new BigQueryError("invalid", "row", "bad"))));
        when(bigQuery.insertAll(any(InsertAllRequest.class))).thenReturn(response);

        assertThat(BigQueryInserts.insertOne(bigQuery, TABLE, "evt-2", Map.of("k", "v"))).isFalse();
        verify(bigQuery, times(1)).insertAll(any(InsertAllRequest.class));
    }

    @Test
    void insertOneRetriesOnceOnTransientRuntimeException() {
        BigQuery bigQuery = mock(BigQuery.class);
        InsertAllResponse ok = mock(InsertAllResponse.class);
        when(ok.hasErrors()).thenReturn(false);
        when(bigQuery.insertAll(any(InsertAllRequest.class)))
                .thenThrow(new RuntimeException("transient"))
                .thenReturn(ok);

        assertThat(BigQueryInserts.insertOne(bigQuery, TABLE, "evt-3", Map.of("k", "v"))).isTrue();
        verify(bigQuery, times(2)).insertAll(any(InsertAllRequest.class));
    }

    @Test
    void insertOneReturnsFalseAfterMaxAttemptsWithoutThrowing() {
        BigQuery bigQuery = mock(BigQuery.class);
        when(bigQuery.insertAll(any(InsertAllRequest.class))).thenThrow(new RuntimeException("down"));

        assertThat(BigQueryInserts.insertOne(bigQuery, TABLE, "evt-4", Map.of("k", "v"))).isFalse();
        verify(bigQuery, times(2)).insertAll(any(InsertAllRequest.class));
    }
}
