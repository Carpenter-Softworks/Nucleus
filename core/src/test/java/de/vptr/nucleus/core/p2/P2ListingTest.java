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
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.fill.HeldContent;
import de.vptr.nucleus.core.parse.ParsePlaces;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.upstream.BrokenBodyException;
import de.vptr.nucleus.core.upstream.TestUpstream;

/** The look-ups in the stored artifacts document. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class P2ListingTest {

    /** A repository as {@code repository(server)} makes it, but with this many places to parse. */
    private static P2Repository withPlaces(final TestUpstream server, final int count)
            throws GeneralSecurityException, IOException {
        final var configured =
                new Repository("p2", Format.P2, URI.create(P2RepositoryTest.PUBLIC_URL), Set.of(Repository.ANONYMOUS),
                        server.mirrors(), Optional.empty(), P2RepositoryTest.FRESHNESS, Set.of(), Optional.empty());
        return new P2Repository(configured, List.of(configured), 1_000_000, (host, cause) -> {
        }, (document, what) -> {
        }, Duration.ofMinutes(1), new ParsePlaces(count));
    }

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
        final var count = 3;
        final var reading = new CountDownLatch(count);
        final var open = new CountDownLatch(1);
        final var lookUps = new ArrayList<FutureTask<Optional<ListedArtifact>>>();
        try (var server = serving(Map.of()); var repository = withPlaces(server, count)) {
            try {
                for (var i = 0; i < count; i++) {
                    final var lookUp =
                            new FutureTask<>(() -> repository.listed(ARTIFACT, new HeldContent(bytes, reading, open)));
                    lookUps.add(lookUp);
                    Thread.ofPlatform().start(lookUp);
                }
                assertTrue(reading.await(10, TimeUnit.SECONDS));
                final var last = new HeldContent(bytes, reading, open);
                final var lookUp = new FutureTask<>(() -> repository.listed(ARTIFACT, last));
                lookUps.add(lookUp);
                final var thread = Thread.ofPlatform().start(lookUp);
                while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TERMINATED) {
                    Thread.onSpinWait();
                }

                assertEquals(Thread.State.WAITING, thread.getState());
                assertFalse(last.wasRead());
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
        try (var server = serving(Map.of()); var repository = withPlaces(server, 2)) {
            for (var i = 0; i <= 2; i++) {
                assertThrows(RefusedDocumentException.class,
                        () -> repository.listed(ARTIFACT, InputStream.nullInputStream()));
            }
        }
    }
}
