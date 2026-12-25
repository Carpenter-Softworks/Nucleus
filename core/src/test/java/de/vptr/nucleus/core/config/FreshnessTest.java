package de.vptr.nucleus.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.vptr.nucleus.core.config.Freshness.Currency;

class FreshnessTest {

    private static final Instant FETCHED = Instant.parse("2026-12-25T00:00:00Z");

    @ParameterizedTest
    @CsvSource({ "10, 20, 0, CURRENT", "10, 20, 9, CURRENT", "10, 20, 10, STALE", "10, 20, 29, STALE",
            "10, 20, 30, EXPIRED", "10, 20, -1, EXPIRED", "0, 20, 0, STALE", "10, 0, 9, CURRENT", "10, 0, 10, EXPIRED",
            "0, 0, 0, EXPIRED" })
    void judgesByAge(final long ttl, final long maxStale, final long age, final Currency expected) {
        final var freshness = new Freshness(Duration.ofSeconds(ttl), Duration.ofSeconds(maxStale), false);
        assertEquals(expected, freshness.at(FETCHED, FETCHED.plusSeconds(age)));
    }
}
