package com.dashboard.api;

import com.dashboard.api.config.AuditProperties;
import com.dashboard.api.config.ReportProperties;
import com.dashboard.api.reports.BigQueryReportRunner;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryException;
import com.google.cloud.bigquery.Field;
import com.google.cloud.bigquery.FieldList;
import com.google.cloud.bigquery.FieldValue;
import com.google.cloud.bigquery.FieldValueList;
import com.google.cloud.bigquery.JobId;
import com.google.cloud.bigquery.LegacySQLTypeName;
import com.google.cloud.bigquery.QueryJobConfiguration;
import com.google.cloud.bigquery.QueryParameterValue;
import com.google.cloud.bigquery.Schema;
import com.google.cloud.bigquery.TableResult;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BigQueryReportRunnerTest {

    private static final ReportProperties REPORT_PROPS =
            new ReportProperties("classpath:reports.json", 10_000_000L, 15_000L, 2);
    private static final AuditProperties AUDIT_PROPS =
            new AuditProperties(32, 512, 4, 120, 300, true, "events", "US", 50, 200, 30, 30, 100_000_000L);

    @SuppressWarnings("unchecked")
    private static ObjectProvider<BigQuery> providerOf(BigQuery bq) {
        ObjectProvider<BigQuery> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bq);
        return provider;
    }

    @Test
    void throws503WhenBigQueryClientIsUnavailable() {
        BigQueryReportRunner runner = new BigQueryReportRunner(providerOf(null), REPORT_PROPS, AUDIT_PROPS, "");

        assertThatThrownBy(() -> runner.run("SELECT 1", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void rejectsUnknownTableMacroWith400() {
        BigQueryReportRunner runner =
                new BigQueryReportRunner(providerOf(mock(BigQuery.class)), REPORT_PROPS, AUDIT_PROPS, "");

        assertThatThrownBy(() -> runner.run("SELECT * FROM {{other_table}}", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void expandsMacroRendersRowsAndTruncatesAtMaxRows() throws Exception {
        BigQuery bq = mock(BigQuery.class);
        TableResult result = mock(TableResult.class);
        Schema schema = Schema.of(FieldList.of(
                Field.of("source_app", LegacySQLTypeName.STRING),
                Field.of("occurred_at", LegacySQLTypeName.TIMESTAMP)));
        when(result.getSchema()).thenReturn(schema);

        FieldValueList r1 = mockRow("continuum-home", 1_750_000_000_000_000L);
        FieldValueList r2 = mockRow("portfolio-ui", null);
        FieldValueList r3 = mockRow("third-row", 1_750_000_001_000_000L);
        when(result.iterateAll()).thenReturn(List.of(r1, r2, r3));
        when(bq.query(any(QueryJobConfiguration.class), any(JobId.class))).thenReturn(result);

        BigQueryReportRunner runner = new BigQueryReportRunner(providerOf(bq), REPORT_PROPS, AUDIT_PROPS, "proj");
        BigQueryReportRunner.Result out = runner.run(
                "SELECT source_app, occurred_at FROM {{all_events}} LIMIT @lim",
                Map.of("lim", QueryParameterValue.int64(10)));

        assertThat(out.columns()).containsExactly("source_app", "occurred_at");
        assertThat(out.truncated()).isTrue();
        assertThat(out.rows()).hasSize(2);
        assertThat(out.rows().get(0).get(0)).isEqualTo("continuum-home");
        assertThat(out.rows().get(0).get(1)).endsWith("Z");
        assertThat(out.rows().get(1).get(1)).isEmpty();

        ArgumentCaptor<QueryJobConfiguration> captor = ArgumentCaptor.forClass(QueryJobConfiguration.class);
        verify(bq).query(captor.capture(), any(JobId.class));
        assertThat(captor.getValue().getQuery()).contains("FROM `proj.events.all_events`");
    }

    @Test
    void mapsBigQueryExceptionTo400AndRuntimeExceptionTo502() throws Exception {
        BigQuery bq = mock(BigQuery.class);
        when(bq.query(any(QueryJobConfiguration.class), any(JobId.class)))
                .thenThrow(new BigQueryException(400, "syntax error"))
                .thenThrow(new RuntimeException("network"));

        BigQueryReportRunner runner = new BigQueryReportRunner(providerOf(bq), REPORT_PROPS, AUDIT_PROPS, "");

        assertThatThrownBy(() -> runner.run("SELECT 1", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThatThrownBy(() -> runner.run("SELECT 1", Map.of()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.BAD_GATEWAY);
    }

    private static FieldValueList mockRow(String app, Long tsMicros) {
        FieldValueList row = mock(FieldValueList.class);
        FieldValue c0 = mock(FieldValue.class);
        when(c0.isNull()).thenReturn(false);
        when(c0.getValue()).thenReturn(app);

        FieldValue c1 = mock(FieldValue.class);
        when(c1.isNull()).thenReturn(tsMicros == null);
        if (tsMicros != null) {
            when(c1.getTimestampValue()).thenReturn(tsMicros);
        }

        when(row.get(0)).thenReturn(c0);
        when(row.get(1)).thenReturn(c1);
        return row;
    }
}
