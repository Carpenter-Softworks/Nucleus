package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

/** A copy of content that can change, and what the requests for it get. */
final class Stored {

    /** Content that is current for ten minutes, and can stand in for a day after that. */
    static final Resource INDEX = index(false);
    /** The same, served also after it was removed upstream. */
    static final Resource KEPT = index(true);
    static final Duration STALE = Duration.ofHours(1);
    static final Duration EXPIRED = Duration.ofDays(2);
    static final byte[] OLD = Contents.ofLength(1000);
    /** Long enough to be passed on as it arrives, where that is allowed. */
    static final byte[] NEW = Contents.ofLength(Contents.HOLD_BACK + 2000);
    static final ContentSource UNUSED = () -> {
        throw new AssertionError("The upstream is not to be asked");
    };
    static final ContentSource UNREACHABLE = () -> {
        throw new UpstreamUnavailableException("upstream.example: 503");
    };
    static final ContentSource REFUSED = () -> {
        throw new RefusedContentException("upstream.example: a web page");
    };
    static final ContentSource GONE = () -> {
        throw FillException.notFound("upstream.example: 404");
    };

    private Stored() {
    }

    private static Resource index(final boolean keepRemoved) {
        return TestCache.resource("index", new Freshness(Duration.ofMinutes(10), Duration.ofDays(1), keepRemoved));
    }

    /** Fetches the old content and lets it age. */
    static void store(final TestCache cache, final Resource resource, final Duration age) throws Exception {
        assertArrayEquals(OLD, cache.request(resource, Contents.sending(OLD, OLD)).body());
        cache.awaitFillsOver();
        cache.index().age(resource.key(), age);
    }

    /** An upstream whose body breaks off with this. */
    static ContentSource breaking(final IOException failure) {
        return () -> new UpstreamResponse(new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw failure;
            }
        }, OptionalLong.of(NEW.length), Optional.empty(), Set.of());
    }

    /** An upstream that declares all of the content and ends the body early. */
    static ContentSource cutOff() {
        return () -> new UpstreamResponse(new ByteArrayInputStream(NEW, 0, NEW.length - 1), OptionalLong.of(NEW.length),
                Optional.empty(), Set.of());
    }

    /** Checks that a GET, or a HEAD, gets this content. */
    static void assertServed(final TestCache cache, final Resource resource, final ContentSource source,
            final boolean head, final byte[] content) throws Exception {
        if (head) {
            final var description = cache.describing(resource, source).get();
            assertEquals(content.length, description.length());
            assertEquals(Optional.of(Contents.sha256(content)), description.sha256());
        } else {
            assertArrayEquals(content, cache.request(resource, source).body());
        }
    }

    /** Checks that a GET, or a HEAD, gets nothing but the reason, and returns what was thrown. */
    static FillException assertRefused(final TestCache cache, final Resource resource, final ContentSource source,
            final boolean head, final Reason reason) {
        final FillException failure;
        if (head) {
            final var description = cache.describing(resource, source);
            failure = assertInstanceOf(FillException.class,
                    assertThrows(ExecutionException.class, description::get).getCause());
        } else {
            final var request = cache.request(resource, source);
            failure = request.failure(FillException.class);
            assertEquals(0, request.received().length);
        }
        assertEquals(reason, failure.reason(), failure::toString);
        return failure;
    }

    /** Removes the only stored file, as eviction does after the entry. */
    static void evict(final TestCache cache, final Resource resource) throws IOException {
        cache.index().evict(resource.key());
        for (final Path file : cache.filesIn("blobs")) {
            Files.delete(file);
        }
    }
}
