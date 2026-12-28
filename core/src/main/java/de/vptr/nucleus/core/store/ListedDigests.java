package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.util.Comparator;
import java.util.Set;
import java.util.SortedSet;

import de.vptr.nucleus.core.digest.Digest;

/**
 * The SHA-256 digests that lists, such as an index of packages, gave for files. A list is named by the key that its
 * bytes are cached under, which never stands for other bytes, so it has to be recorded only once. Digests are added and
 * none is removed or replaced. Implementations are safe for concurrent use, each method is atomic, and its effect is
 * committed when it returns. A failure to read or write throws {@link IOException}, and the effect may then be in place
 * or not.
 *
 * <p>
 * The records go by repository and path, not by the key's upstream: a changed login or URL must not lose them, as for
 * first uses, and a list is named by the hash of its bytes.
 */
public interface ListedDigests {

    /** Whether the files of this list, an index under its immutable key, are on record. */
    boolean isRecorded(ResourceKey list) throws IOException;

    /**
     * All digests that lists gave for the file; several are alternatives. If none did, the digest of the file's first
     * use, if it has one, whose bytes stay (ADR-17), else nothing.
     */
    Set<Digest> find(ResourceKey file) throws IOException;

    /**
     * Records the files of a list in the list's repository, all or nothing. The set must be in the natural order of its
     * entries, the same for every caller, or two lists that share files can deadlock.
     */
    void record(ResourceKey list, SortedSet<Entry> files) throws IOException;

    /** One digest that a list gives for a file, by its canonical path. */
    record Entry(String path, Digest sha256) implements Comparable<Entry> {

        private static final Comparator<Entry> ORDER =
                Comparator.comparing(Entry::path).thenComparing(entry -> entry.sha256().hex());

        @Override
        public int compareTo(final Entry other) {
            return ORDER.compare(this, other);
        }
    }
}
