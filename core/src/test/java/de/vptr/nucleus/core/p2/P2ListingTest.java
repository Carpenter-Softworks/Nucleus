package de.vptr.nucleus.core.p2;

import static de.vptr.nucleus.core.p2.P2RepositoryTest.ARTIFACT;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.damaged;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.jar;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.listing;
import static de.vptr.nucleus.core.p2.P2RepositoryTest.repository;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.upstream.BrokenBodyException;

/** The look-ups in the stored artifacts document. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class P2ListingTest {

    @Test
    void findsTheArtifactInTheStoredDocument() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var stored = jar("artifacts.xml", listing("sha-256", "a")).getBytes(ISO_8859_1);
            final var other = new P2File.Artifact(P2File.Artifact.Kind.PLUGIN, "a.c", "1.2.3", "nested/");

            assertEquals(Optional.of(new ListedArtifact(Map.of("download.checksum.sha-256", "a"))),
                    repository.listed(ARTIFACT, new ByteArrayInputStream(stored)));
            assertEquals(Optional.empty(), repository.listed(other, new ByteArrayInputStream(stored)));
        }
    }

    @Test
    void passesOnWhatTheStoredDocumentThrowsAndClosesIt() throws Exception {
        final var broken = new BrokenBodyException("stalled");
        final var closed = new CountDownLatch(1);
        try (var server = serving(Map.of()); var repository = repository(server); var stored = new InputStream() {
            @Override
            public int read() throws IOException {
                throw broken;
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) throws IOException {
                throw broken;
            }

            @Override
            public void close() {
                closed.countDown();
            }
        }) {
            assertSame(broken, assertThrows(BrokenBodyException.class, () -> repository.listed(ARTIFACT, stored)));
            assertEquals(0, closed.getCount());
        }
    }

    @Test
    void refusesDamagedStoredJarWithoutQuotingIt() throws Exception {
        final var stored = damaged("artifacts.xml", listing("sha-256", "a"));
        try (var server = serving(Map.of()); var repository = repository(server)) {
            final var failure = assertThrows(IOException.class,
                    () -> repository.listed(ARTIFACT, new ByteArrayInputStream(stored)));

            assertEquals("The stored artifacts document: a damaged archive", failure.getMessage());
            assertNull(failure.getCause());
        }
    }

    @Test
    void runsNoMoreLookUpsAtOnceThanThereArePlaces() throws Exception {
        final var bytes = jar("artifacts.xml", listing("sha-256", "a")).getBytes(ISO_8859_1);
        final var reading = new CountDownLatch(ParsePlaces.COUNT);
        final var open = new CountDownLatch(1);
        final var lookUps = new ArrayList<FutureTask<Optional<ListedArtifact>>>();
        try (var server = serving(Map.of()); var repository = repository(server)) {
            try {
                for (var i = 0; i < ParsePlaces.COUNT; i++) {
                    final var lookUp =
                            new FutureTask<>(() -> repository.listed(ARTIFACT, new Held(bytes, reading, open)));
                    lookUps.add(lookUp);
                    Thread.ofPlatform().start(lookUp);
                }
                assertTrue(reading.await(10, TimeUnit.SECONDS));
                final var last = new Held(bytes, reading, open);
                final var lookUp = new FutureTask<>(() -> repository.listed(ARTIFACT, last));
                lookUps.add(lookUp);
                final var thread = Thread.ofPlatform().start(lookUp);
                while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TERMINATED) {
                    Thread.onSpinWait();
                }

                assertEquals(Thread.State.WAITING, thread.getState());
                assertFalse(last.wasRead);
            } finally {
                open.countDown();
            }
            for (final var lookUp : lookUps) {
                assertEquals(Optional.of(new ListedArtifact(Map.of("download.checksum.sha-256", "a"))),
                        lookUp.get(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void givesThePlaceBackIfTheLookUpFails() throws Exception {
        try (var server = serving(Map.of()); var repository = repository(server)) {
            for (var i = 0; i <= ParsePlaces.COUNT; i++) {
                assertThrows(RefusedDocumentException.class,
                        () -> repository.listed(ARTIFACT, InputStream.nullInputStream()));
            }
        }
    }

    /** A stored document that notes that it was read, and gives nothing out before the latch is open. */
    private static final class Held extends FilterInputStream {

        private final CountDownLatch reading;
        private final CountDownLatch open;
        private volatile boolean wasRead;

        Held(final byte[] content, final CountDownLatch reading, final CountDownLatch open) {
            super(new ByteArrayInputStream(content));
            this.reading = reading;
            this.open = open;
        }

        @Override
        public int read() throws IOException {
            this.hold();
            return super.read();
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            this.hold();
            return super.read(buffer, offset, length);
        }

        private void hold() throws IOException {
            if (!this.wasRead) {
                this.wasRead = true;
                this.reading.countDown();
            }
            try {
                this.open.await();
            } catch (final InterruptedException e) {
                throw new IOException(e);
            }
        }
    }
}
