package com.dashboard.api;

import com.dashboard.api.config.AuditProperties;
import com.dashboard.api.events.AppRegistry;
import com.dashboard.api.ingest.BigQuerySchemaProvisioner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.gax.paging.Page;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.Dataset;
import com.google.cloud.bigquery.DatasetId;
import com.google.cloud.bigquery.DatasetInfo;
import com.google.cloud.bigquery.JobId;
import com.google.cloud.bigquery.QueryJobConfiguration;
import com.google.cloud.bigquery.Table;
import com.google.cloud.bigquery.TableId;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BigQuerySchemaProvisionerTest {

    private static final AppRegistry APPS =
            new AppRegistry(new DefaultResourceLoader(), new ObjectMapper(), "classpath:apps-ok.json");

    private static AuditProperties props(boolean bqEnabled) {
        return new AuditProperties(32, 512, 4, 120, 300, bqEnabled, "events", "US", 50, 200, 30, 30, 100_000_000L);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<BigQuery> providerOf(BigQuery bq) {
        ObjectProvider<BigQuery> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bq);
        return provider;
    }

    @Test
    void skipsWhenDisabledOrBigQueryMissing() {
        BigQuery bq = mock(BigQuery.class);
        new BigQuerySchemaProvisioner(APPS, providerOf(bq), props(true), false, "proj").provision();
        new BigQuerySchemaProvisioner(APPS, providerOf(bq), props(false), true, "proj").provision();
        new BigQuerySchemaProvisioner(APPS, providerOf(null), props(true), true, "proj").provision();

        verifyNoInteractions(bq);
    }

    @Test
    void createsDatasetMissingTablesAndRebuildsAllEventsView() throws Exception {
        BigQuery bq = mock(BigQuery.class);
        when(bq.getDataset(DatasetId.of("events"))).thenReturn(null);

        @SuppressWarnings("unchecked")
        Page<Table> emptyPage = mock(Page.class);
        when(emptyPage.iterateAll()).thenReturn(List.of());
        when(bq.listTables("events")).thenReturn(emptyPage);

        BigQuerySchemaProvisioner provisioner =
                new BigQuerySchemaProvisioner(APPS, providerOf(bq), props(true), true, "my-proj");
        provisioner.provision();

        verify(bq).create(any(DatasetInfo.class));

        ArgumentCaptor<QueryJobConfiguration> sqlCaptor = ArgumentCaptor.forClass(QueryJobConfiguration.class);
        verify(bq, times(2)).query(sqlCaptor.capture(), any(JobId.class));

        List<String> ddls = sqlCaptor.getAllValues().stream().map(QueryJobConfiguration::getQuery).toList();
        assertThat(ddls.get(0)).contains("CREATE TABLE IF NOT EXISTS `my-proj.events.task_app_tasks`");
        assertThat(ddls.get(1)).contains("CREATE OR REPLACE VIEW `my-proj.events.all_events` AS");
        assertThat(ddls.get(1)).contains("SELECT 'tasks' AS domain, * FROM `my-proj.events.task_app_tasks`");
    }

    @Test
    void skipsDdlWhenTablesAndViewAlreadyExist() throws Exception {
        BigQuery bq = mock(BigQuery.class);
        when(bq.getDataset(DatasetId.of("events"))).thenReturn(mock(Dataset.class));

        List<Table> existing = new ArrayList<>();
        for (String name : List.of("task_app_tasks", "all_events")) {
            Table t = mock(Table.class);
            when(t.getTableId()).thenReturn(TableId.of("events", name));
            existing.add(t);
        }
        @SuppressWarnings("unchecked")
        Page<Table> page = mock(Page.class);
        when(page.iterateAll()).thenReturn(existing);
        when(bq.listTables("events")).thenReturn(page);

        new BigQuerySchemaProvisioner(APPS, providerOf(bq), props(true), true, "").provision();

        verify(bq, never()).create(any(DatasetInfo.class));
        verify(bq, never()).query(any(QueryJobConfiguration.class));
        verify(bq, never()).query(any(QueryJobConfiguration.class), any(JobId.class));
    }

    @Test
    void failsSoftWhenBigQueryThrows() {
        BigQuery bq = mock(BigQuery.class);
        when(bq.getDataset(eq(DatasetId.of("events")))).thenThrow(new RuntimeException("permission denied"));

        new BigQuerySchemaProvisioner(APPS, providerOf(bq), props(true), true, "").provision();
    }
}
