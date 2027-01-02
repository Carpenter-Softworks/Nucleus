package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import de.vptr.nucleus.core.config.Downloads;
import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.StoreLimits;
import de.vptr.nucleus.core.upstream.TestUpstream;

/**
 * What the tests of a format's repository set up and check: fills into a store, the repository's configuration and what
 * its sources give.
 */
public final class TestFills {

    private TestFills() {
    }

    /** Fills into a store of its own in this directory, which refuses what has one of these digests. */
    public static CacheFills open(final Path root, final Digest... denied) throws IOException {
        return open(root, new InMemoryCacheIndex(), denied);
    }

    /** The same with this index, for a test that changes what it holds. */
    public static CacheFills open(final Path root, final InMemoryCacheIndex index, final Digest... denied)
            throws IOException {
        return open(root, index, new DenyRules(Set.of(denied), Map.of()));
    }

    /** The same with these deny rules. */
    public static CacheFills open(final Path root, final InMemoryCacheIndex index, final DenyRules rules)
            throws IOException {
        return new CacheFills(BlobStore.open(root, index, new StoreLimits(Long.MAX_VALUE, Map.of(), 0), rules),
                FillLimits.of(Downloads.DEFAULTS), (key, cause) -> {
                }, Thread::startVirtualThread);
    }

    /** All of the content as UTF-8 text. Its length is known by the time it can be read. */
    public static String content(final CacheFills fills, final Resource resource, final ContentSource source)
            throws IOException {
        try (var request = fills.request(resource, "client", source); var reader = request.open()) {
            final var buffer = ByteBuffer.allocate(Math.toIntExact(reader.description().length()));
            while (buffer.hasRemaining()) {
                reader.read(buffer);
            }
            assertEquals(-1, reader.read(ByteBuffer.allocate(1)));
            return new String(buffer.array(), StandardCharsets.UTF_8);
        }
    }

    /** The whole body of an upstream's response. */
    public static String text(final UpstreamResponse response) throws IOException {
        return new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** The fetch itself fails like this, with exactly this message. */
    public static <T extends IOException> T assertFails(final Class<T> type, final String message,
            final ContentSource source) {
        final var failure = assertThrows(type, source::fetch);
        assertEquals(message, failure.getMessage());
        return failure;
    }

    /** A repository of these mirrors that everybody may read. */
    public static Repository repository(final Format format, final String publicUrl, final Freshness freshness,
            final List<Upstream> mirrors) {
        return new Repository(format.name().toLowerCase(Locale.ROOT), format, URI.create(publicUrl),
                Set.of(Repository.ANONYMOUS), mirrors, Optional.empty(), freshness, Set.of(), Optional.empty());
    }

    /** The source gives exactly this content. */
    public static void assertFetches(final String content, final ContentSource source) throws IOException {
        try (var response = source.fetch()) {
            assertEquals(content, text(response));
        }
    }

    /**
     * Stores the content in a store of its own, lets it go stale and has the upstream answer anew. The stored copy then
     * stands in, or the request is refused.
     *
     * @param answers
     *            what the server serves, which {@code changed} replaces after the first request
     */
    public static void assertRefresh(final Path root, final Resource resource, final ContentSource source,
            final TestUpstream server, final Map<String, String> answers, final Map<String, String> changed,
            final boolean standsIn) throws IOException {
        final var index = new InMemoryCacheIndex();
        final var fills = open(root, index);
        final var stored = content(fills, resource, source);
        index.age(resource.key(), resource.freshness().orElseThrow().ttl().plusSeconds(1));
        answers.putAll(changed);
        final var asked = server.requests().size();
        if (standsIn) {
            assertEquals(stored, content(fills, resource, source));
        } else {
            assertEquals(FillException.Reason.FAILED, refusal(fills, resource, source).reason());
        }
        assertTrue(server.requests().size() > asked);
    }

    /** Why a request for the resource got no content. */
    public static FillException refusal(final CacheFills fills, final Resource resource, final ContentSource source) {
        try (var request = fills.request(resource, "client", source)) {
            return assertThrows(FillException.class, request::open);
        }
    }
}
