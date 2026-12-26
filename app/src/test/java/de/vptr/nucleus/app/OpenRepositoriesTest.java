package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Store;

/** A repository that cannot be set up, which stops the start. */
class OpenRepositoriesTest {

    /** The first one is of another format, so it is never opened. */
    private static final NucleusConfig CONFIG = new NucleusConfig(
            List.of(repository("other", Format.NPM), repository("first", Format.MAVEN),
                    repository("second", Format.MAVEN), repository("third", Format.MAVEN)),
            List.of(), new Store(Path.of("unused").toAbsolutePath(), 1), Set.of());

    private final List<String> events = new ArrayList<>();

    @Test
    void closesWhatIsOpenAndNamesTheRepository() {
        final var failure =
                assertThrows(IllegalStateException.class, () -> OpenRepositories.openAll(CONFIG, Format.MAVEN,
                        repository -> this.open(repository, () -> this.events.add("closed " + repository.name()))));
        assertEquals("Repository \"second\" cannot be set up (IOException)", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(List.of("opened first", "closed first"), this.events);
    }

    @Test
    void reportsFailureToCloseBesideTheProblem() {
        final var closing = new IOException("closing");
        final var failure = assertThrows(IllegalStateException.class,
                () -> OpenRepositories.openAll(CONFIG, Format.MAVEN, repository -> this.open(repository, () -> {
                    throw closing;
                })));
        assertArrayEquals(new Throwable[] { closing }, failure.getSuppressed());
    }

    private Closeable open(final Repository repository, final Closeable opened) throws IOException {
        if ("second".equals(repository.name())) {
            throw new IOException("a value of the configuration");
        }
        this.events.add("opened " + repository.name());
        return opened;
    }

    private static Repository repository(final String name, final Format format) {
        return new Repository(name, format, URI.create("https://maven.example.org/" + name + "/"),
                Set.of(Repository.ANONYMOUS), List.of(), Optional.empty(),
                new Freshness(Duration.ZERO, Duration.ZERO, false), Set.of());
    }
}
