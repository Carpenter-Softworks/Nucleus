package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import de.vptr.nucleus.app.store.IndexTables;
import de.vptr.nucleus.app.ui.HtmlTables;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/** The status page of several repositories, formats and mirrors, before and after clients asked for files. */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UiStatusTest extends LinkRequests {

    private static final Pattern TIME = Pattern.compile("(?<=at )(\\d{4}-\\d\\d-\\d\\d) (\\d\\d:\\d\\d:\\d\\d) UTC");
    private static final String NOTHING = "no answer and no failure since the start";

    @SuppressWarnings("NullAway.Init") // Set by the test resource, see RepositoryUpstream.inject.
    RepositoryUpstream upstream;

    @Inject
    AgroalDataSource dataSource;

    @BeforeEach
    @AfterEach
    void emptyTables() throws SQLException {
        IndexTables.empty(this.dataSource);
        this.upstream.reset();
    }

    /** One test, since what the requests of another one showed would stay until the application stops. */
    @Test
    void showsWhatRequestsShowedOfEachMirror() throws Exception {
        final var host = "localhost:" + this.upstream.port();
        final var name = RepositoryUpstream.packageName();
        final var asked = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        this.upstream.answer("/npm/" + name, exchange -> {
            asked.countDown();
            await(release);
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        final var before = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            final var client = clients.submit(() -> this.getTarget("/npm/" + name, ACCEPTED_HOST));
            try {
                asked.await();
                final var running = this.page();
                assertTrue(running.contains("<p>Downloads from upstreams: 1 running, at most 31 at once</p>"), running);
                assertEquals(List.of(
                        List.of("Repository", "Format", "Address", "Readers", "Quota", "Fresh for",
                                "Stale for at most"),
                        List.of("releases", "maven", "https://npm.example.org/maven/", "anonymous", "17 MiB",
                                "10 minutes", "7 days"),
                        List.of("restricted", "maven", "https://npm.example.org/restricted/", "needs a token",
                                "none of its own", "10 minutes", "7 days"),
                        List.of("nvd", "nvd", "https://npm.example.org/nvd/", "anonymous", "17 MiB", "10 minutes",
                                "7 days"),
                        List.of("npm", "npm", "https://npm.example.org/npm/", "anonymous", "17 MiB", "10 minutes",
                                "7 days"),
                        List.of("p2", "p2", "https://npm.example.org/p2/", "anonymous", "17 MiB", "10 minutes",
                                "7 days"),
                        List.of("p2-restricted", "p2", "https://npm.example.org/p2-restricted/", "needs a token",
                                "none of its own", "10 minutes", "7 days"),
                        List.of("pypi", "pypi", "https://npm.example.org/pypi/", "anonymous", "none of its own",
                                "10 minutes", "7 days"),
                        List.of("pypi-proxy", "pypi", "https://npm.example.org/pypi-proxy/", "anonymous",
                                "none of its own", "10 minutes", "7 days"),
                        List.of("apt", "apt", "https://npm.example.org/apt/", "anonymous", "none of its own",
                                "10 minutes", "7 days"),
                        List.of("apt-restricted", "apt", "https://npm.example.org/apt-restricted/", "needs a token",
                                "none of its own", "10 minutes", "7 days"),
                        List.of("oci", "oci", "https://oci.example.org/", "anonymous", "none of its own", "10 minutes",
                                "7 days"),
                        List.of("oci-open", "oci", "https://oci.example.org/open/", "anonymous", "none of its own",
                                "10 minutes", "7 days"),
                        List.of("oci-restricted", "oci", "https://private.example.org/private/", "needs a token",
                                "none of its own", "10 minutes", "7 days"),
                        List.of("oci-token", "oci", "https://oci.example.org/token/", "anonymous", "none of its own",
                                "10 minutes", "7 days"),
                        List.of("oci-mixed", "oci", "https://mixed.example.org/", "anonymous", "none of its own",
                                "10 minutes", "7 days"),
                        List.of("oci-mixed-private", "oci", "https://mixed.example.org/private/", "needs a token",
                                "none of its own", "10 minutes", "7 days"),
                        List.of("mixed-releases", "maven", "https://mixed.example.org/maven/", "needs a token",
                                "none of its own", "10 minutes", "7 days"),
                        List.of("Repository", "Mirror", "Last answer", "Last failure"),
                        List.of("releases", host + " (1 of 2)", NOTHING, ""),
                        List.of("releases", host + " (2 of 2)", NOTHING, ""), List.of("restricted", host, NOTHING, ""),
                        List.of("nvd", host, NOTHING, ""), List.of("npm", host, NOTHING, ""),
                        List.of("p2", host, NOTHING, ""), List.of("p2-restricted", host, NOTHING, ""),
                        List.of("pypi", host, NOTHING, ""), List.of("pypi-proxy", host, NOTHING, ""),
                        List.of("apt", host, NOTHING, ""), List.of("apt-restricted", host, NOTHING, ""),
                        List.of("oci", host, NOTHING, ""), List.of("oci-open", host, NOTHING, ""),
                        List.of("oci-restricted", host, NOTHING, ""), List.of("oci-token", host, NOTHING, ""),
                        List.of("oci-mixed", host, NOTHING, ""), List.of("oci-mixed-private", host, NOTHING, ""),
                        List.of("mixed-releases", host, NOTHING, "")), HtmlTables.rows(running));
            } finally {
                release.countDown();
            }
            assertTrue(client.get().startsWith("HTTP/1.1 404 "));
        }

        final var file = this.upstream.publishArtifact("two", "content".getBytes(StandardCharsets.US_ASCII));
        this.upstream.refuse("/one/" + file, 503);
        assertTrue(this.getTarget("/maven/" + file, ACCEPTED_HOST).startsWith("HTTP/1.1 200 "));

        final var page = this.page();
        assertTrue(page.contains("<p>Downloads from upstreams: 0 running, "), page);
        // The mirrors that no request reached are left out: the lines of them all are checked above.
        assertEquals(
                List.of(List.of("releases", host + " (1 of 2)", "", "last failed at T: " + host + ": status 503"),
                        List.of("releases", host + " (2 of 2)", "last answered at T", ""),
                        List.of("npm", host, "last answered at T", "")),
                HtmlTables.rows(TIME.matcher(page).replaceAll("T")).subList(19, 29).stream()
                        .filter(row -> !NOTHING.equals(row.get(2))).toList());
        final var times = TIME.matcher(page).results().map(UiStatusTest::instant).toList();
        assertEquals(3, times.size());
        for (final var time : times) {
            assertFalse(time.isBefore(before) || time.isAfter(Instant.now()), page);
        }
    }

    private String page() throws IOException {
        final var response = this.getTarget("/", "Host: ui.example.org", "Nucleus-UI-Proof: " + this.upstream.proof);
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        return response;
    }

    private static Instant instant(final MatchResult time) {
        return Instant.parse(time.group(1) + "T" + time.group(2) + "Z");
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
