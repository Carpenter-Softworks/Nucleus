package de.vptr.nucleus.core.store;

import java.nio.file.Path;

/**
 * A cached resource whose content is on disk.
 *
 * @param entry
 *            what the index records about it
 * @param file
 *            the complete, verified content; read-only for callers, since other resources may share it
 */
public record StoredBlob(CacheEntry entry, Path file) {
}
