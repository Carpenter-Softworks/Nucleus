package de.vptr.nucleus.core.parse;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

import javax.xml.stream.XMLStreamException;

/**
 * The stream that a reader of the JDK reads from, which keeps the exception that the stream threw. The XML reader wraps
 * it in an {@link XMLStreamException} of its own, which looks like damage in the document, and both that reader and the
 * one for ZIP take an {@code EOFException} for the end of their input in places. The type of the exception says what
 * happened: a cut connection or an interrupt is no refusal.
 */
final class SourceStream extends FilterInputStream {

    private Optional<IOException> thrown = Optional.empty();

    SourceStream(final InputStream content) {
        super(content);
    }

    @Override
    public int read() throws IOException {
        // readNBytes comes back to the read below, where the exception is kept.
        final var one = this.readNBytes(1);
        return one.length == 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        try {
            return super.read(buffer, offset, length);
        } catch (final IOException e) {
            this.thrown = Optional.of(e);
            throw e;
        }
    }

    /** Kept too: the JDK's reader closes its stream itself at the end of the document. */
    @Override
    public void close() throws IOException {
        try {
            super.close();
        } catch (final IOException e) {
            this.thrown = Optional.of(e);
            throw e;
        }
    }

    /**
     * Throws what this stream threw, if it did: the JDK's reader takes an {@code EOFException} after the root, as a cut
     * archive throws it, for the end of the document.
     */
    void intact() throws IOException {
        if (this.thrown.isPresent()) {
            throw this.thrown.get();
        }
    }

    /** What a failure of the reader stands for: the exception of this stream if it threw one, or else a refusal. */
    IOException behind(final XMLStreamException failure) {
        return this.thrown.orElseGet(() -> Parsers.refusal(failure));
    }

}
