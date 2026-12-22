package de.vptr.nucleus.core.config;

/** A secret value that does not show when it is printed. A record would print it. */
public final class Secret {

    private final String value;

    public Secret(final String value) {
        this.value = value;
    }

    public String reveal() {
        return this.value;
    }

    @Override
    public String toString() {
        return "***";
    }
}
