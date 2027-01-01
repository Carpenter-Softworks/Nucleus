package de.vptr.nucleus.core.upstream;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

/** One request whose outcome several threads need: one of them runs it and the others wait for it. */
public final class SharedFetch<T> {

    /** The request. */
    @FunctionalInterface
    public interface Source<T> {

        /** Makes the request. */
        T fetch() throws IOException;
    }

    private final Task task;
    private final Consumer<SharedFetch<T>> onFailure;

    /**
     * A fetch that has not run yet.
     *
     * @param onFailure
     *            is called with this before anyone is told of a failure, so that the next asks anew. It must not throw,
     *            or those who wait would wait forever
     */
    public SharedFetch(final Source<T> source, final Consumer<SharedFetch<T>> onFailure) {
        this.task = new Task(source);
        this.onFailure = onFailure;
    }

    /**
     * Runs the source if nobody has, else waits for the one that does. Throws what the source threw, the very
     * exception, so that its type stays. If this thread is interrupted while it waits for another:
     * InterruptedIOException with the message given and the InterruptedException as its cause, and the thread stays
     * interrupted.
     */
    @SuppressWarnings("PMD.PreserveStackTrace") // the cause itself is thrown, so that its type stays
    public T get(final String whenInterrupted) throws IOException {
        // Every caller, so that a fetch whose first one died before it ran is run by the next. It does nothing for a
        // fetch that runs or is done.
        this.task.run();
        try {
            return this.task.get();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            final var interruption = new InterruptedIOException(whenInterrupted);
            interruption.initCause(e);
            throw interruption;
        } catch (final ExecutionException e) {
            // A source throws no other checked exception than an IOException.
            final var cause = e.getCause();
            if (cause instanceof final IOException failure) {
                throw failure;
            }
            if (cause instanceof final Error error) {
                throw error;
            }
            throw (RuntimeException) cause;
        }
    }

    /** What the source returned; empty while it runs, before it ran and after a failure. */
    public Optional<T> result() {
        return this.task.state() == Future.State.SUCCESS ? Optional.of(this.task.resultNow()) : Optional.empty();
    }

    private final class Task extends FutureTask<T> {

        private Task(final Source<T> source) {
            super(source::fetch);
        }

        @Override
        protected void setException(final Throwable failure) {
            SharedFetch.this.onFailure.accept(SharedFetch.this);
            super.setException(failure);
        }
    }
}
