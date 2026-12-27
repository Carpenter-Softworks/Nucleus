package de.vptr.nucleus.core.parse;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * The named entry of an archive. Ends only after the whole archive was checked.
 *
 * <p>
 * The archive is read with {@link ArchiveReader} and its limits and refusals. An archive without the entry is refused
 * with a {@link RefusedDocumentException} too. The entry's content comes out as it is read, and what follows it in the
 * archive is checked before the end of this stream: use nothing from the entry before that end. The exceptions of the
 * JDK for a damaged archive can quote it: never log their messages or pass them on. What the archive's stream throws
 * leaves as it is. After an exception, every further read fails.
 */
public final class UnpackedEntry extends SteppedStream {

    private final ArchiveReader archive;
    private final String name;
    /** Set once the archive stands at the entry. */
    private boolean found;

    /** Reads the entry of that name from the given archive, whose stream {@link #close()} closes. */
    public UnpackedEntry(final InputStream archive, final String name) {
        super("The entry was refused or closed before");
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
