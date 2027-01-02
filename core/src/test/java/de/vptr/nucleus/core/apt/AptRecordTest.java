package de.vptr.nucleus.core.apt;

import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.fill.HeldContent;
import de.vptr.nucleus.core.fill.TestFills;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.store.ListedDigests;
import de.vptr.nucleus.core.store.ResourceKey;
import de.vptr.nucleus.core.upstream.TestUpstream;

/** What an apt repository puts on record of its indexes. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AptRecordTest {

    private static final String SHA256 = "ab".repeat(32);
    private static final byte[] INDEX = bytes("Filename: pool/a_1.0_all.deb\nSHA256: " + SHA256 + "\n");
    /** The start of a GZIP with a method that there is not, and far more than is read ahead. */
    private static final byte[] DAMAGED = bytes("\u001f\u008b" + "\0".repeat(100_000));

    private final Records records = new Records();

    private static byte[] bytes(final String text) {
        return text.getBytes(ISO_8859_1);
    }

    private static AptRepository repository(final TestUpstream server) throws GeneralSecurityException, IOException {
        return repository(server, new ParsePlaces(2));
    }

    private static AptRepository repository(final TestUpstream server, final ParsePlaces places)
            throws GeneralSecurityException, IOException {
        return new AptRepository(
                TestFills.repository(Format.APT, "https://nucleus.example/apt/",
                        new Freshness(Duration.ofMinutes(5), Duration.ofMinutes(1), false), server.mirrors()),
                10_000, (host, cause) -> {
                }, Duration.ofMinutes(1), places);
    }

    private static AptFile.HashedIndex index(final int number) {
        return new AptFile.HashedIndex("dists/" + number + "/main/binary-amd64/",
                new Digest(DigestAlgorithm.SHA256, SHA256));
    }

    private static InputStream stream(final byte[] content) {
        return new ByteArrayInputStream(content);
    }

    /** Content that fails at its end, as one does that is not what its hash names. */
    private static InputStream unproven(final byte[] content) {
        return new FilterInputStream(stream(content)) {
            @Override
            public int read() throws IOException {
                return failAtEnd(super.read());
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                return failAtEnd(super.read(buffer, offset, length));
            }
        };
    }

    private static int failAtEnd(final int result) throws IOException {
        if (result < 0) {
            throw new IOException("Not the content of the hash");
        }
        return result;
    }

    private static InputStream unreadable() {
        return unproven(new byte[0]);
    }

    @Test
    void recordsThePackagesThatCanBeAskedFor() throws Exception {
        final var content = bytes("""
                Filename: pool/b_2_all.deb
                SHA256: %1$s

                Filename: ./pool/a_1.0_all.deb
                SHA256: %1$s

                Filename: pool/upper_1_all.deb
                SHA256: %2$s

                Filename: pool/short_1_all.deb
                SHA256: abc

                Filename: pool/source.tar.gz
                SHA256: %1$s
                """.formatted(SHA256, "CD".repeat(32)));
        final var index = new AptFile.HashedIndex("debian/", new Digest(DigestAlgorithm.SHA256, SHA256));
        try (var server = serving(Map.of()); var repository = repository(server)) {
            assertTrue(repository.record(index, stream(content), this.records));

            assertEquals(
                    List.of("a/1.0/-/debian/pool/a_1.0_all.deb " + SHA256, "b/2/-/debian/pool/b_2_all.deb " + SHA256,
                            "upper/1/-/debian/pool/upper_1_all.deb " + "cd".repeat(32)),
                    this.records.files());
            assertTrue(this.records.isRecorded(repository.resource(index).key()));
        }
    }

    @Test
    void recordsEveryDigestThatIsGivenForOnePath() throws Exception {
        final var content = bytes("""
                Filename: pool/a_1.0_all.deb
                SHA256: %s

                Filename: ./pool/a_1.0_all.deb
                SHA256: %s
                """.formatted(SHA256, "12".repeat(32)));
        try (var server = serving(Map.of()); var repository = repository(server)) {
            repository.record(index(0), stream(content), this.records);

            assertEquals(
                    List.of("a/1.0/-/pool/a_1.0_all.deb " + "12".repeat(32), "a/1.0/-/pool/a_1.0_all.deb " + SHA256),
                    this.records.files());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "BZh91AY", "<html>Sign in</html>" })
    void recordsNothingOfContentInFormThatIsNotRead(final String content) throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            assertFalse(repository.record(index(0), stream(bytes(content)), this.records));
            assertFalse(this.records.isRecorded(repository.resource(index(0)).key()));
        }
    }

    @Test
    void recordsNothingFromContentThatIsNotProven() throws Exception {
        final var packed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(packed)) {
            gzip.write(INDEX);
        }
        // The reader stops at what follows the GZIP, long before the end.
        packed.writeBytes(new byte[100_000]);
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var failure = assertThrows(IOException.class,
                    () -> repository.record(index(0), unproven(packed.toByteArray()), this.records));

            assertEquals("Not the content of the hash", failure.getMessage());
            assertFalse(this.records.isRecorded(repository.resource(index(0)).key()));
            assertEquals(List.of(), this.records.files());
        }
    }

    @Test
    void refusesAgainWithoutReadingWhatWasRefused() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var first = assertThrows(RefusedDocumentException.class,
                    () -> repository.record(index(0), stream(DAMAGED), this.records));

            assertSame(first, assertThrows(RefusedDocumentException.class,
                    () -> repository.record(index(0), unreadable(), this.records)));
        }
    }

    @Test
    void remembersNoRefusalOfContentThatIsNotProvenAndNoOtherFailure() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            assertThrows(IOException.class, () -> repository.record(index(0), unproven(DAMAGED), this.records));
            assertTrue(repository.record(index(0), stream(INDEX), this.records));

            this.records.broken = true;
            assertThrows(IOException.class, () -> repository.record(index(1), stream(INDEX), this.records));
            this.records.broken = false;
            assertTrue(repository.record(index(1), stream(INDEX), this.records));
        }
    }

    @Test
    void forgetsTheOldestRefusalFirst() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            for (var i = 0; i <= AptRepository.MAX_REFUSED; i++) {
                final var index = index(i);
                assertThrows(RefusedDocumentException.class,
                        () -> repository.record(index, stream(DAMAGED), this.records));
            }

            assertThrows(RefusedDocumentException.class, () -> repository.record(index(1), unreadable(), this.records));
            assertTrue(repository.record(index(0), stream(INDEX), this.records));
        }
    }

    /** Those that wait for a place read nothing, since the index is on record once they get one. */
    @Test
    void parsesNewIndexNoMoreOftenThanThereArePlaces() throws Exception {
        final var count = 3;
        final var reading = new CountDownLatch(count);
        final var open = new CountDownLatch(1);
        final var requests = new ArrayList<FutureTask<Boolean>>();
        final var waiting = new ArrayList<HeldContent>();
        try (var server = serving(Map.of()); var repository = repository(server, new ParsePlaces(count))) {
            try {
                for (var i = 0; i < count; i++) {
                    final var content = new HeldContent(INDEX, reading, open);
                    final var request = new FutureTask<>(() -> repository.record(index(0), content, this.records));
                    requests.add(request);
                    Thread.ofPlatform().start(request);
                }
                assertTrue(reading.await(10, TimeUnit.SECONDS));
                for (var i = 0; i < 3; i++) {
                    final var content = new HeldContent(INDEX, reading, open);
                    waiting.add(content);
                    final var request = new FutureTask<>(() -> repository.record(index(0), content, this.records));
                    requests.add(request);
                    final var thread = Thread.ofPlatform().start(request);
                    while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TERMINATED) {
                        Thread.onSpinWait();
                    }
                    assertEquals(Thread.State.WAITING, thread.getState());
                    assertFalse(content.wasRead());
                }
            } finally {
                open.countDown();
            }
            for (final var request : requests) {
                assertTrue(request.get(10, TimeUnit.SECONDS));
            }
            assertTrue(this.records.calls.get() <= count, () -> this.records.calls + " records");
            assertTrue(waiting.stream().noneMatch(content -> content.wasRead()));
        }
    }

    /** The records in memory. */
    private static final class Records implements ListedDigests {

        private final Set<ResourceKey> lists = ConcurrentHashMap.newKeySet();
        private final Set<Entry> entries = ConcurrentHashMap.newKeySet();
        private final AtomicInteger calls = new AtomicInteger();
        private volatile boolean broken;

        @Override
        public boolean isRecorded(final ResourceKey list) throws IOException {
            if (this.broken) {
                throw new IOException("The database is away");
            }
            return this.lists.contains(list);
        }

        @Override
        public Set<Digest> find(final ResourceKey file) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void record(final ResourceKey list, final SortedSet<Entry> files) {
            this.calls.incrementAndGet();
            this.entries.addAll(files);
            this.lists.add(list);
        }

        List<String> files() {
            return this.entries.stream().sorted().map(entry -> entry.path() + " " + entry.sha256().hex()).toList();
        }
    }
}
