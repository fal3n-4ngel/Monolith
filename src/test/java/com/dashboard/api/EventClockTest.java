package com.dashboard.api;

import com.dashboard.api.ingest.EventClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class EventClockTest {

    private static final Instant NOW = Instant.parse("2026-06-15T12:00:00Z");

    @Test
    void fallsBackToServerTimeWhenClaimedIsNullOrNonPositive() {
        assertThat(EventClock.resolve(null, NOW)).isEqualTo(NOW.toEpochMilli());
        assertThat(EventClock.resolve(0L, NOW)).isEqualTo(NOW.toEpochMilli());
        assertThat(EventClock.resolve(-500L, NOW)).isEqualTo(NOW.toEpochMilli());
    }

    @Test
    void acceptsClaimedTimestampWithin24Hours() {
        long sixHoursAgo = NOW.minus(Duration.ofHours(6)).toEpochMilli();
        long exact24Hours = NOW.plus(Duration.ofHours(24)).toEpochMilli();

        assertThat(EventClock.resolve(sixHoursAgo, NOW)).isEqualTo(sixHoursAgo);
        assertThat(EventClock.resolve(exact24Hours, NOW)).isEqualTo(exact24Hours);
    }

    @Test
    void rejectsClaimedTimestampDriftedBeyond24Hours() {
        long tooOld = NOW.minus(Duration.ofHours(25)).toEpochMilli();
        long tooFuture = NOW.plus(Duration.ofHours(25)).toEpochMilli();

        assertThat(EventClock.resolve(tooOld, NOW)).isEqualTo(NOW.toEpochMilli());
        assertThat(EventClock.resolve(tooFuture, NOW)).isEqualTo(NOW.toEpochMilli());
    }
}
