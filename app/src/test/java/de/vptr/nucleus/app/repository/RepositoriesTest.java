package de.vptr.nucleus.app.repository;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;

/** A repository that cannot be set up, which stops the start. */
class RepositoriesTest {

    private static final List<Repository> REPOSITORIES = Stream.of("first", "second", "third")
            .map(name -> new Repository(name, Format.MAVEN, URI.create("https://maven.example.org/" + name + "/"),
                    Set.of(Repository.ANONYMOUS), List.of(), Optional.empty(),
                    new Freshness(Duration.ZERO, Duration.ZERO, false), Set.of(), Optional.empty()))
            .toList();

    private final List<String> events = new ArrayList<>();

    @Test
    void closesWhatIsOpenAndNamesTheRepository() {
        final var failure = assertThrows(IllegalStateException.class, () -> Repositories.openAll(REPOSITORIES,
                repository -> this.open(repository, () -> this.events.add("closed " + repository.name()))));
        assertEquals("Repository \"second\" cannot be set up (IOException)", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(List.of("opened first", "closed first"), this.events);
    }

    @Test
    void reportsFailureToCloseBesideTheProblem() {
        final var closing = new IOException("closing");
        final var failure = assertThrows(IllegalStateException.class,
                () -> Repositories.openAll(REPOSITORIES, repository -> this.open(repository, () -> {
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
}
