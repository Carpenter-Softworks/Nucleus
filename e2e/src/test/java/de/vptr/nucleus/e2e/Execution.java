package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;

/**
 * A client's command that has ended in its container: the exit code, the output, which names the client first, and the
 * directory that the command filled.
 */
record Execution(String client, GenericContainer<?> container, ExecConfig command, String directory, int exitCode,
        String output) {

    /** Runs the command and waits for its end. */
    static Execution of(final String client, final GenericContainer<?> container, final ExecConfig command,
            final String directory) throws IOException, InterruptedException {
        final var result = container.execInContainer(command);
        return new Execution(client, container, command, directory, result.getExitCode(),
                client + "\n" + result.getStdout() + result.getStderr());
    }

    /** Returns whether the command failed by itself: an exit code of 124 is the time limit's, not a refusal. */
    boolean failed() {
        return this.exitCode != 0 && this.exitCode != 124;
    }

    /** Runs the same command once more, on what it left behind. */
    Execution again() throws IOException, InterruptedException {
        return of(this.client, this.container, this.command, this.directory);
    }

    /** Returns the SHA-256 of a file in the directory, or nothing if it is not there. */
    Optional<String> sha256(final String file) throws IOException, InterruptedException {
        final var result = this.container.execInContainer("sha256sum", this.directory + "/" + file);
        return result.getExitCode() == 0 ? Optional.of(result.getStdout().substring(0, 64)) : Optional.empty();
    }

    /** Returns a text file in the directory. */
    String read(final String file) {
        return this.container.copyFileFromContainer(this.directory + "/" + file,
                in -> new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
}
