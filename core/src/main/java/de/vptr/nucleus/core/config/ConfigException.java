package de.vptr.nucleus.core.config;

import java.io.Serial;

/** The configuration file cannot be used. The message names the file, the line and the key, but quotes no value. */
public final class ConfigException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    ConfigException(final String message) {
        super(message);
    }

    ConfigException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
