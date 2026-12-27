package de.vptr.nucleus.core.parse;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * The named entry of an archive. Ends only after {@link ArchiveReader} read what follows the entry.
 *
 * <p>
 * The archive is read with {@link ArchiveReader} and its limits and refusals. An archive without the entry is refused
 * with a {@link RefusedDocumentException} too. The entry's content comes out as it is read: use nothing from it before
 * the end of this stream. What follows the entry is checked with the gaps that {@link ArchiveReader} names, so the
 * original archive must not be passed on. The exceptions of the JDK for a damaged archive can quote it: never log their
 * messages or pass them on. What the archive's stream throws leaves as it is. After an exception, every further read
 * fails.
 */
public final class UnpackedEntry extends SteppedStream {

    private final ArchiveReader archive;
    private final String name;
    /** Set once the archive stands at the entry. */
    private boolean found;

    /** Reads the entry of that name from the given archive, whose stream {@link #close()} closes. */
    public UnpackedEntry(final InputStream archive, final String name) {
        this.archive = new ArchiveReader(archive);
        this.name = name;
    }

    @Override
    Optional<InputStream> step() throws IOException {
        if (!this.found) {
            this.find();
            return Optional.of(this.archive.content());
        }
        // The entry has ended. ArchiveReader stays at the end, so asking again does no harm.
        var entry = this.archive.next();
        while (entry.isPresent()) {
            entry = this.archive.next();
        }
        return Optional.empty();
    }

    /** Closes the archive's stream too, without reading the rest. */
    @Override
    public void close() throws IOException {
        super.close();
        this.archive.close();
    }

    private void find() throws IOException {
        var entry = this.archive.next();
        while (!entry.equals(Optional.of(this.name))) {
            if (entry.isEmpty()) {
                throw new RefusedDocumentException("The archive lacks the entry that was asked for");
            }
            entry = this.archive.next();
        }
        this.found = true;
    }
}
