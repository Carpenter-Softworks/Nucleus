package de.vptr.nucleus.core.config;

/**
 * The places for downloads from upstreams: how many run at once. Each number is at least one.
 *
 * @param total
 *            all downloads together
 * @param perUpstream
 *            from one upstream
 * @param perClient
 *            for one client
 * @param perClientWhenIdle
 *            one client goes beyond its share only while fewer than this many run in all
 */
public record Downloads(int total, int perUpstream, int perClient, int perClientWhenIdle) {

    /** What the configuration file leaves out. */
    public static final Downloads DEFAULTS = new Downloads(32, 16, 8, 12);
}
