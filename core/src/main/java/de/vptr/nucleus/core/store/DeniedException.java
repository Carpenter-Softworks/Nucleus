package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.io.Serial;

/** A rule of the {@link DenyRules} names a resource's path or its content. */
public final class DeniedException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String rule;

    /** Refuses because of this rule: a digest as {@code sha256:<hex>}, or a path as the rule has it. */
    public DeniedException(final String rule) {
        super("A deny rule names " + rule);
        this.rule = rule;
    }

    /** The rule, not what was asked for. */
    public String rule() {
        return this.rule;
    }
}
