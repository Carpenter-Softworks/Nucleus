package de.vptr.nucleus.core.parse;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.Semaphore;

/**
 * The places for documents of any size that are parsed on a request's thread. Such a reading keeps a processor busy, up
 * to about 50 ms for a large artifacts document and 1 s for a large package index, on a virtual thread. Without a
 * bound, some dozens of them at once keep every carrier thread busy, and no other request gets a turn. One instance
 * serves all formats and repositories, since they share the processors. A place is also held while a package index is
 * put on record, so that those who wait for it find it there. A look-up in a page of PyPI from memory takes one too, on
 * a fill's thread.
 */
public final class ParsePlaces {

    private final Semaphore places;

    /**
     * Makes the places.
     *
     * @param count
     *            how many readings run at once, at least one
     */
    public ParsePlaces(final int count) {
        this.places = new Semaphore(count, true);
    }

    /**
     * Runs the reading once a place is free, which it waits for, and frees the place however the reading ends. An
     * interrupt ends the wait, without a place taken: InterruptedIOException with the InterruptedException as its
     * cause, and the thread stays interrupted.
     */
    public <T> T run(final Reading<T> reading) throws IOException {
        try {
            this.places.acquire();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            final var interruption = new InterruptedIOException("Interrupted while waiting for a place to parse");
            interruption.initCause(e);
            throw interruption;
        }
        try {
            return reading.read();
        } finally {
            this.places.release();
        }
    }

    /** What is done while the place is held. */
    @FunctionalInterface
    public interface Reading<T> {
        /** Reads the document. */
        T read() throws IOException;
    }
}
