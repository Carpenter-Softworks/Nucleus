package de.vptr.nucleus.e2e;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.ToStringConsumer;

/** Starts the containers whose own output says why they did not start. */
final class Containers {

    private Containers() {
    }

    /**
     * Starts a container. A failed start removes it, and without a logging provider what Testcontainers logs about it
     * is lost: so its output is collected while it runs, and a failure carries it.
     */
    static void start(final GenericContainer<?> container) {
        final var output = new ToStringConsumer();
        container.withLogConsumer(output);
        try {
            container.start();
        } catch (final RuntimeException e) {
            final var text = output.toUtf8String();
            throw new IllegalStateException(text.isEmpty() ? "the container wrote nothing" : text, e);
        }
    }
}
