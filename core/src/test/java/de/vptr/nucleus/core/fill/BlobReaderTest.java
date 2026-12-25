package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Which part of the content a reader gives. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BlobReaderTest {

    private static final byte[] CONTENT = Contents.ofLength(2 * HOLD_BACK + 1000);
    private static final ContentSource UNUSED = () -> {
        throw new IOException("There must be no fetch");
    };

    /** A part of the content, as {@link BlobReader#select} takes it. */
    private record Part(long offset, long count) {
    }

    @TempDir
    private Path root;

    @ParameterizedTest
    @CsvSource({ "0, 0", "0, 132072", "10, 5", "1000, 100000", "132071, 1", "132072, 0" })
    void selectedPartIsReadAndNothingElse(final int offset, final int count) throws Exception {
        final var cache = new TestCache(this.root);
        assertArrayEquals(CONTENT, cache.request(Contents.sending(CONTENT, CONTENT)).body());
        cache.awaitFillsOver();
        final var part = new Request(() -> {
            final var reader = cache.open(UNUSED);
            assertThrows(IndexOutOfBoundsException.class, () -> reader.select(-1, 1));
            assertThrows(IndexOutOfBoundsException.class, () -> reader.select(0, -1));
            assertThrows(IndexOutOfBoundsException.class, () -> reader.select(1, CONTENT.length));
            reader.select(offset, count);
            return reader;
        });
        assertArrayEquals(Arrays.copyOfRange(CONTENT, offset, offset + count), part.body());
        cache.assertNothingLeft();
    }

    /** Also a part that reaches the end: a client could continue a refused download with it. */
    @Test
    void unverifiedContentCannotBeCutShort() throws Exception {
        final var cache = new TestCache(this.root);
        final var upstream = new FedUpstream(CONTENT);
        final var reader = cache.open(upstream, () -> upstream.send(CONTENT));
        final var length = CONTENT.length;
        reader.select(0, length);
        Stream.of(new Part(0, length - 1), new Part(100, length - 100), new Part(132_000, length - 132_000),
                new Part(length, 0), new Part(0, 0))
                .forEach(part -> assertThrows(IllegalStateException.class,
                        () -> reader.select(part.offset(), part.count()), part.toString()));
        final var whole = new Request(() -> reader);
        cache.awaitParked(1);
        assertArrayEquals(Arrays.copyOf(CONTENT, length - HOLD_BACK), whole.received());
        assertEquals(new Description(length, Optional.empty(), Optional.empty()), reader.description());
        upstream.end();
        assertArrayEquals(CONTENT, whole.body());
        cache.assertNothingLeft();
    }
}
