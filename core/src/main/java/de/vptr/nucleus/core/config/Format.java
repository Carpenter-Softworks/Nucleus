package de.vptr.nucleus.core.config;

import java.util.Locale;

/** A repository format, written in lower case in the configuration file. */
public enum Format {
    APT, MAVEN, NPM, NVD, OCI, P2, PYPI;

    @Override
    public String toString() {
        return this.name().toLowerCase(Locale.ROOT);
    }
}
