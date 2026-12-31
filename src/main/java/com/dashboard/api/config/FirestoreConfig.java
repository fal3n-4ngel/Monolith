package com.dashboard.api.config;

import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.FirestoreOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

/**
 * Lazy Firestore client for the shared control-plane registry (apps, dynamic API keys).
 * Boots cleanly even when GCP credentials are absent.
 */
@Configuration
public class FirestoreConfig {

    private static final Logger log = LoggerFactory.getLogger(FirestoreConfig.class);

    @Value("${dashboard.gcp.project-id:}")
    private String projectId;

    @Bean
    @Lazy
    public Firestore firestore() {
        FirestoreOptions.Builder options = FirestoreOptions.newBuilder();
        if (projectId != null && !projectId.isBlank()) {
            options.setProjectId(projectId.trim());
        }
        Firestore client = options.build().getService();
        log.info("[Firestore] Client initialized for project [{}]", projectId);
        return client;
    }
}
