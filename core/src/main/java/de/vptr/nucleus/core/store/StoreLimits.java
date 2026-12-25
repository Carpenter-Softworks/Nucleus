package de.vptr.nucleus.core.store;

import java.util.Map;

/**
 * How much room the store may take. All numbers are bytes.
 *
 * @param total
 *            the most that all content may take, downloads under way included
 * @param repositories
 *            the most that some repositories may each take of it, by name. Content that several repositories share
 *            counts in full in each of them and once in the total
 * @param reserve
 *            how much of the disk stays free: a download that would leave less is refused
 */
public record StoreLimits(long total, Map<String, Long> repositories, long reserve) {

    /** Copies the map. */
    public StoreLimits {
        repositories = Map.copyOf(repositories);
    }
}
