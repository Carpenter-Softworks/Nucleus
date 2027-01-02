package de.vptr.nucleus.core.config;

/**
 * The limits that depend on the machine.
 *
 * @param lookUps
 *            how many large documents are searched at once, for all repositories together; at least one
 */
public record Limits(int lookUps) {

    /** What the configuration file leaves out. Half the processors, so that other requests still get a turn. */
    public static final Limits DEFAULTS = new Limits(Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
}
