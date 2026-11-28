package com.dashboard.api.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.RejectedExecutionHandler;

/**
 * Async thread pool configuration for BigQuery ingest and Discord notifications.
 */
@Configuration
@EnableAsync
@EnableConfigurationProperties({AuditProperties.class, ReportProperties.class})
public class IngestInfrastructureConfig {

    private static final Logger log = LoggerFactory.getLogger(IngestInfrastructureConfig.class);

    @Bean("bigqueryExecutor")
    TaskExecutor bigqueryExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("ingest-bq-");
        executor.setRejectedExecutionHandler(discardAndLog("bigqueryExecutor"));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    /** Dedicated thread pool for Discord webhooks to prevent pool contention with BigQuery. */
    @Bean("discordExecutor")
    TaskExecutor discordExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("ingest-discord-");
        executor.setRejectedExecutionHandler(discardAndLog("discordExecutor"));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    private static RejectedExecutionHandler discardAndLog(String poolName) {
        return (task, executor) -> log.warn(
                "[Async] {} queue full ({} queued); dropping task", poolName, executor.getQueue().size());
    }
}
