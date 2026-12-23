package de.vptr.nucleus.core.config;

import java.io.Serial;

/**
 * The configuration file cannot be used. The message names the file and, for a problem at a key, the line and the path.
 * It quotes neither a value nor an unknown key.
 */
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
