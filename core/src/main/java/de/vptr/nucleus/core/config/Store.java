package de.vptr.nucleus.core.config;

import java.nio.file.Path;

/**
 * Where cached content is kept and how much room it may take. {@code directory} is absolute; {@code quota} is in bytes,
 * more than zero, and covers all repositories together.
 */
public record Store(Path directory, long quota) {
}
