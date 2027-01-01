package de.vptr.nucleus.core.store;

import java.nio.file.Path;

import de.vptr.nucleus.core.config.Freshness;

/**
 * A cached resource whose content is on disk.
 *
 * @param entry
 *            what the index records about it
 * @param file
 *            the complete content; read-only for callers, since other resources may share it
 * @param currency
 *            what the content's age allowed when it was looked up; always current for content that never changes and
 *            for content just published. {@link Freshness.Currency#DENIED} whatever its age if a deny rule names the
 *            digest of content that can change, or of what it embeds
 */
public record StoredBlob(CacheEntry entry, Path file, Freshness.Currency currency) {
}
