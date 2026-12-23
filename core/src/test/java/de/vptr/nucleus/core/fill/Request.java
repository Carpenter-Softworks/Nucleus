package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

import de.vptr.nucleus.core.fill.FillException.Reason;

/** A request on a virtual thread of its own, which opens a resource, reads it to the end and closes it. */
final class Request {

    private final ByteArrayOutputStream received = new ByteArrayOutputStream();
    private final FutureTask<byte[]> body;
    private final Thread thread;

    Request(final Callable<BlobReader> opening) {
        this.body = new FutureTask<>(() -> {
            try (var reader = opening.call()) {
                final var buffer = ByteBuffer.allocate(10_000);
                while (reader.read(buffer) >= 0) {
                    this.received.write(buffer.array(), 0, buffer.position());
                    buffer.clear();
                }
            }
            return this.received();
        });
        this.thread = Thread.ofVirtual().start(this.body);
    }

    /** What the client has so far. */
    byte[] received() {
        return this.received.toByteArray();
    }

    /** What the client has in the end, if it got everything. */
    byte[] body() throws Exception {
        return this.body.get();
    }

    /** Why the client did not get everything. */
    <T extends Throwable> T failure(final Class<T> type) {
        return assertInstanceOf(type, assertThrows(ExecutionException.class, this.body::get).getCause());
    }

    /** What went wrong with the fill, as this client's exception says. */
    <T extends Throwable> T fillFailure(final Class<T> type) {
        final var failure = this.failure(FillException.class);
        assertEquals(Reason.FAILED, failure.reason());
        return assertInstanceOf(type, failure.getCause());
    }

    boolean succeeded() throws InterruptedException {
        this.thread.join();
        return this.body.state() == Future.State.SUCCESS;
    }

    void interrupt() {
        this.thread.interrupt();
    }
}
