package de.vptr.nucleus.core.store;

import java.io.IOException;
import java.util.Set;
import java.util.SortedMap;

import de.vptr.nucleus.core.digest.Digest;

/**
 * The SHA-256 digests that lists, such as an index of packages, gave for files. A list is named by the key that its
 * bytes are cached under, which never stands for other bytes, so it has to be recorded only once. Digests are added and
 * none is removed or replaced. Implementations are safe for concurrent use, each method is atomic, and its effect is
 * committed when it returns. A failure to read or write throws {@link IOException}, and the effect may then be in place
 * or not.
 */
public interface ListedDigests {

    /** Whether the files of this list, an index under its immutable key, are on record. */
    boolean isRecorded(ResourceKey list) throws IOException;

    /** All digests on record for the file; several are alternatives. */
    Set<Digest> find(ResourceKey file) throws IOException;

    /**
     * Records the files of a list, canonical path to SHA-256, in the list's repository and upstream, all or nothing.
     * The map must be in the order of its keys, the same for every caller, or two lists that share files can deadlock.
     */
    void record(ResourceKey list, SortedMap<String, Digest> files) throws IOException;
}
