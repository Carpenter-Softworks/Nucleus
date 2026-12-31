package de.vptr.nucleus.e2e;

import java.io.IOException;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.ToStringConsumer;

/** Starts the containers whose own output says why they did not start, and pauses them. */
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

    /** What {@link #whilePaused} runs. */
    @FunctionalInterface
    interface Action<T> {
        T run() throws IOException, InterruptedException;
    }

    /** Runs the action while the container is paused, so that nothing that asks it gets an answer. */
    static <T> T whilePaused(final GenericContainer<?> container, final Action<T> action)
            throws IOException, InterruptedException {
        final var docker = container.getDockerClient();
        docker.pauseContainerCmd(container.getContainerId()).exec();
        try {
            return action.run();
        } finally {
            docker.unpauseContainerCmd(container.getContainerId()).exec();
        }
    }
}
