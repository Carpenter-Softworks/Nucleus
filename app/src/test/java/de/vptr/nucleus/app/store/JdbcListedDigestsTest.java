package de.vptr.nucleus.app.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import jakarta.inject.Inject;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.store.ListedDigests;
import de.vptr.nucleus.core.store.ResourceKey;
import io.quarkus.test.junit.QuarkusTest;

/** Every test has a repository of its own in the shared database, so that none has to empty the tables. */
@QuarkusTest
class JdbcListedDigestsTest {

    @Inject
    ListedDigests digests;

    @Inject
    DataSource dataSource;

    private final String repository = UUID.randomUUID().toString();
    private final ResourceKey list = this.key("lists/a");
    private final ResourceKey otherList = this.key("lists/b");
    private final Digest first = IndexTables.randomSha256();
    private final Digest second = IndexTables.randomSha256();

    @Test
    void recordedFilesAreFoundWithTheirList() throws Exception {
        assertFalse(this.digests.isRecorded(this.list));
        assertEquals(Set.of(), this.digests.find(this.key("x/1")));
        this.digests.record(this.list, files("x/1", this.first, "x/2", this.second));
        assertTrue(this.digests.isRecorded(this.list));
        assertFalse(this.digests.isRecorded(this.otherList));
        assertEquals(Set.of(this.first), this.digests.find(this.key("x/1")));
        assertEquals(Set.of(this.second), this.digests.find(this.key("x/2")));
        assertEquals(Set.of(), this.digests.find(this.list));
    }

    /** The bytes of a first use stay, also without the lists, but never beside what a list names. */
    @Test
    void givesTheFirstUseWhereNoListNamesDigest() throws Exception {
        final var file = this.key("x/1");
        new JdbcCacheIndex(this.dataSource).claimFirstUse(file, this.first);
        assertEquals(Set.of(this.first), this.digests.find(file));
        this.digests.record(this.list, files("x/1", this.second));
        assertEquals(Set.of(this.second), this.digests.find(file));
    }

    @Test
    void emptyListIsRecorded() throws Exception {
        this.digests.record(this.list, new TreeSet<>());
        assertTrue(this.digests.isRecorded(this.list));
    }

    @Test
    void anotherListAddsAnAlternativeAndRemovesNothing() throws Exception {
        this.digests.record(this.list, files("x/1", this.first, "x/2", this.first));
        this.digests.record(this.otherList, files("x/1", this.second));
        assertEquals(Set.of(this.first, this.second), this.digests.find(this.key("x/1")));
        assertEquals(Set.of(this.first), this.digests.find(this.key("x/2")));
    }

    @Test
    void listCanBeRecordedAgain() throws Exception {
        this.digests.record(this.list, files("x/1", this.first));
        this.digests.record(this.list, files("x/1", this.first));
        assertTrue(this.digests.isRecorded(this.list));
        assertEquals(Set.of(this.first), this.digests.find(this.key("x/1")));
    }

    /** Many files in common, which a different order of insertion could deadlock. */
    @RepeatedTest(10)
    void overlappingListsCanBeRecordedAtOnce() throws Exception {
        final var lists = List.of(this.list, this.otherList);
        final var files = List.of(this.numbered(0, 4000), this.numbered(2000, 6000));
        final var start = new CyclicBarrier(lists.size());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var records = IntStream.range(0, lists.size()).mapToObj(i -> executor.submit(() -> {
                start.await();
                this.digests.record(lists.get(i), files.get(i));
                return null;
            })).toList();
            for (final var each : records) {
                each.get();
            }
        }
        assertTrue(this.digests.isRecorded(this.list));
        assertTrue(this.digests.isRecorded(this.otherList));
        for (final var path : List.of("x/10000", "x/13000", "x/15999")) {
            assertEquals(Set.of(this.first), this.digests.find(this.key(path)));
        }
    }

    @Test
    void refusedDigestLeavesNeitherFilesNorList() throws Exception {
        final var tooLong = Digest.ofBytes(DigestAlgorithm.SHA512, new byte[64]);
        assertThrows(IOException.class, () -> this.digests.record(this.list, files("x/1", this.first, "x/2", tooLong)));
        assertFalse(this.digests.isRecorded(this.list));
        assertEquals(Set.of(), this.digests.find(this.key("x/1")));
    }

    /** The lock holds the statement up until its time is over, and neither the files nor the list are on record. */
    @Test
    void listThatCannotBeMarkedLeavesNoFiles() throws Exception {
        final var limited = new JdbcListedDigests(this.dataSource, 1, 1, 1);
        try (var locking = this.dataSource.getConnection(); var statement = locking.createStatement()) {
            locking.setAutoCommit(false);
            statement.execute("LOCK TABLE listing IN EXCLUSIVE MODE");
            final var failure =
                    assertThrows(IOException.class, () -> limited.record(this.list, files("x/1", this.first)));
            // query_canceled
            assertEquals("57014", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
            locking.rollback();
        }
        assertFalse(this.digests.isRecorded(this.list));
        assertEquals(Set.of(), this.digests.find(this.key("x/1")));
    }

    @Test
    void anotherRepositorySeesNothing() throws Exception {
        this.digests.record(this.list, files("x/1", this.first));
        final var elsewhere = UUID.randomUUID().toString();
        assertEquals(Set.of(), this.digests.find(new ResourceKey(elsewhere, "first upstream", "x/1")));
        assertFalse(this.digests.isRecorded(new ResourceKey(elsewhere, "first upstream", this.list.path())));
    }

    /** A changed login or URL changes the key's upstream. */
    @Test
    void anotherUpstreamSeesTheRecords() throws Exception {
        this.digests.record(this.list, files("x/1", this.first));
        assertEquals(Set.of(this.first), this.digests.find(new ResourceKey(this.repository, "second upstream", "x/1")));
        assertTrue(this.digests.isRecorded(new ResourceKey(this.repository, "second upstream", this.list.path())));
    }

    private ResourceKey key(final String path) {
        return new ResourceKey(this.repository, "first upstream", path);
    }

    private static SortedSet<ListedDigests.Entry> files(final String path, final Digest digest) {
        return new TreeSet<>(Set.of(new ListedDigests.Entry(path, digest)));
    }

    private static SortedSet<ListedDigests.Entry> files(final String path, final Digest digest, final String otherPath,
            final Digest otherDigest) {
        final var files = files(path, digest);
        files.add(new ListedDigests.Entry(otherPath, otherDigest));
        return files;
    }

    /** Files with numbers of the same length, so that the two lists of a test share a range of them. */
    private SortedSet<ListedDigests.Entry> numbered(final int from, final int to) {
        final var files = new TreeSet<ListedDigests.Entry>();
        IntStream.range(from, to).forEach(i -> files.add(new ListedDigests.Entry("x/" + (10_000 + i), this.first)));
        return files;
    }
}
