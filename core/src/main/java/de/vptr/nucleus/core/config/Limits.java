package de.vptr.nucleus.core.config;

/**
 * The limits that depend on the machine.
 *
 * @param lookUps
 *            how many large documents are searched at once, for all repositories together; at least one
 * @param pypiPages
 *            the most bytes of pages that a repository of the format pypi keeps in memory. A larger page is not kept,
 *            nor one above 16 MiB
 */
public record Limits(int lookUps, long pypiPages) {

    /** What the configuration file leaves out. Half the processors, so that other requests still get a turn. */
    public static final Limits DEFAULTS =
            new Limits(Math.max(1, Runtime.getRuntime().availableProcessors() / 2), 64L << 20);
}
