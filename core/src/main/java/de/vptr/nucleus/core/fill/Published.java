package de.vptr.nucleus.core.fill;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;

import de.vptr.nucleus.core.store.StoredBlob;

/** Verified content in its final place. */
record Published(StoredBlob blob) implements Content {

    @Override
    public long length() {
        return this.blob.entry().size();
    }

    @Override
    public long released() {
        return this.length();
    }

    @Override
    public FileChannel open() throws IOException {
        return FileChannel.open(this.blob.file(), StandardOpenOption.READ);
    }
}
