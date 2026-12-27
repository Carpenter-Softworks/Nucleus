package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.StoreLimits;

/** The fills that the tests of a format's repository run through. */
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
        return new CacheFills(BlobStore.open(root, index, new StoreLimits(Long.MAX_VALUE, Map.of(), 0),
                new DenyRules(Set.of(denied), Map.of())), FillLimits.defaults(), (key, cause) -> {
                }, Thread::startVirtualThread);
    }

    /** All of the content, whose length was declared, as UTF-8 text. */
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

    /** All of content whose length may not be declared, as UTF-8 text. */
    public static String bytes(final CacheFills fills, final Resource resource, final ContentSource source)
            throws IOException {
        try (var request = fills.request(resource, "client", source); var reader = request.open()) {
            final var content = new ByteArrayOutputStream();
            final var buffer = ByteBuffer.allocate(1024);
            while (reader.read(buffer.clear()) >= 0) {
                content.write(buffer.array(), 0, buffer.position());
            }
            return content.toString(StandardCharsets.UTF_8);
        }
    }

    /** Why a request for the resource got no content. */
    public static FillException refusal(final CacheFills fills, final Resource resource, final ContentSource source) {
        try (var request = fills.request(resource, "client", source)) {
            return assertThrows(FillException.class, request::open);
        }
    }
}
