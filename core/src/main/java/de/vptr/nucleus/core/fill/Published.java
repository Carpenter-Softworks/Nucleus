package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

import de.vptr.nucleus.core.store.StoredBlob;

/** Verified content in its final place. */
record Published(StoredBlob blob) implements Content {

    @Override
    public Description description() {
        final var entry = this.blob.entry();
        return new Description(entry.size(), entry.contentType(), Optional.of(entry.sha256()));
    }

    @Override
    public long released() {
        return this.blob.entry().size();
    }

    @Override
    public FileChannel open() throws IOException {
        return FileChannel.open(this.blob.file(), StandardOpenOption.READ);
    }
}
