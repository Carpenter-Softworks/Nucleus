package de.vptr.nucleus.core.apt;

import static de.vptr.nucleus.core.apt.AptRepositoryTest.IN_RELEASE;
import static de.vptr.nucleus.core.apt.AptRepositoryTest.RELEASE;
import static de.vptr.nucleus.core.apt.AptRepositoryTest.RELEASE_PATH;
import static de.vptr.nucleus.core.apt.AptRepositoryTest.repository;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.fill.TestFills;

/** What becomes of the files of an apt repository in the store. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AptFillTest {

    /** A 200 that is refused leaves the stored {@code InRelease} in place; a 403 does not. */
    @ParameterizedTest
    @ValueSource(strings = { "a web page", "403" })
    void keepsStoredInReleaseIfItsRefreshIsRefused(final String answer, @TempDir final Path root) throws Exception {
        final var files = new ConcurrentHashMap<>(Map.of(RELEASE_PATH, file(IN_RELEASE)));
        final var changed = Map.of(RELEASE_PATH, "403".equals(answer) ? status(403) : file("<html></html>"));
        try (var server = serving(files); var repository = repository(server)) {
            TestFills.assertRefresh(root, repository.resource(RELEASE), repository.source(RELEASE), server, files,
                    changed, !"403".equals(answer));
        }
    }
}
