package de.vptr.nucleus.core.nvd;

import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.DATE;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.FEED;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.FEED_PATH;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.JSON;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.META;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.META_PATH;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.asked;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.chunked;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.meta;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.packed;
import static de.vptr.nucleus.core.nvd.NvdRepositoryTest.repository;
import static de.vptr.nucleus.core.upstream.TestUpstream.file;
import static de.vptr.nucleus.core.upstream.TestUpstream.serving;
import static de.vptr.nucleus.core.upstream.TestUpstream.status;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.digest.UntrustedContentException;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.fill.FillException;
import de.vptr.nucleus.core.fill.TestFills;

/** What becomes of the files of an NVD repository in the store. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NvdFillTest {

    /** The stored content of the feed of that date, one {@code char} per byte. */
    private static String feed(final CacheFills fills, final NvdRepository repository, final FeedMeta asked)
            throws IOException {
        try (var request = fills.request(repository.feed(FEED, asked), "client", repository.feedSource(FEED, asked));
                var reader = request.open()) {
            final var content = ByteBuffer.allocate(4096);
            var read = 0;
            while (read >= 0) {
                read = reader.read(content);
            }
            return ISO_8859_1.decode(content.flip()).toString();
        }
    }

    @Test
    void fetchesFeedOncePerDate(@TempDir final Path root) throws Exception {
        final var first = packed(JSON);
        final var json = "{}".getBytes(UTF_8);
        final var second = packed(json);
        final var later = DATE.plusSeconds(60);
        final var files = new ConcurrentHashMap<>(
                Map.of(META_PATH, file(meta(DATE, first.length(), JSON)), FEED_PATH, file(first)));
        final var fills = TestFills.open(root);
        try (var server = serving(files); var repository = repository(server)) {
            assertEquals(first, feed(fills, repository, asked(DATE)));
            assertEquals(first, feed(fills, repository, asked(DATE)));
            assertEquals(2, server.requests().size());

            files.put(META_PATH, file(meta(later, second.length(), json)));
            files.put(FEED_PATH, file(second));
            assertEquals(second, feed(fills, repository, asked(later, json)));
            assertEquals(4, server.requests().size());

            assertEquals(first, feed(fills, repository, asked(DATE)));
            assertEquals(4, server.requests().size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "another hash", "damaged GZIP", "optional header field", "another length" })
    void publishesNothingThatDoesNotFitItsMeta(final String fault, @TempDir final Path root) throws Exception {
        final var packed = packed(JSON);
        final var unpacked = "another hash".equals(fault) ? new byte[0] : JSON;
        final var meta = meta(DATE, "another length".equals(fault) ? packed.length() + 1 : packed.length(), unpacked);
        final var sent = switch (fault) {
            // The last byte is the length in the trailer.
            case "damaged GZIP" -> packed.substring(0, packed.length() - 1) + "x";
            // The flag for a file name.
            case "optional header field" -> packed.substring(0, 3) + "\b" + packed.substring(4);
            default -> packed;
        };
        final var expected = Set.of("optional header field", "another length").contains(fault) ? IOException.class
                : UntrustedContentException.class;
        final var fills = TestFills.open(root);
        try (var server = serving(
                Map.of(META_PATH, file(meta), FEED_PATH, "another length".equals(fault) ? chunked(sent) : file(sent)));
                var repository = repository(server)) {
            for (var i = 1; i <= 2; i++) {
                final var failure = TestFills.refusal(fills, repository.feed(FEED, asked(DATE, unpacked)),
                        repository.feedSource(FEED, asked(DATE, unpacked)));
                assertEquals(FillException.Reason.FAILED, failure.reason());
                assertEquals(expected, Objects.requireNonNull(failure.getCause()).getClass());
                assertEquals(2 * i, server.requests().size());
            }
        }
    }

    @Test
    void servesStoredMetaWhileItIsCurrent(@TempDir final Path root) throws Exception {
        final var fills = TestFills.open(root);
        try (var server = serving(Map.of(META_PATH, file(meta(DATE, 7, JSON)))); var repository = repository(server)) {
            for (var i = 0; i < 2; i++) {
                try (var request = fills.request(repository.meta(META), "client", repository.metaSource(META))) {
                    request.open().close();
                }
            }
            assertEquals(1, server.requests().size());
        }
    }

    /** A 200 that is refused leaves the stored {@code .meta} in place; a 403 does not. */
    @ParameterizedTest
    @ValueSource(strings = { "no .meta", "403" })
    void keepsStoredMetaIfItsRefreshIsRefused(final String answer, @TempDir final Path root) throws Exception {
        final var files = new ConcurrentHashMap<>(Map.of(META_PATH, file(meta(DATE, 7, JSON))));
        final var changed = Map.of(META_PATH, "403".equals(answer) ? status(403) : file("<html></html>"));
        // The repository of the other tests keeps no stale copy.
        final var freshness = new Freshness(Duration.ofHours(1), Duration.ofHours(1), false);
        try (var server = serving(files);
                var repository = new NvdRepository(
                        TestFills.repository(Format.NVD, "https://nucleus.example/nvd/", freshness, server.mirrors()),
                        1000, (host, cause) -> {
                        }, Duration.ofMinutes(1))) {
            TestFills.assertRefresh(root, repository.meta(META), repository.metaSource(META), server, files, changed,
                    !"403".equals(answer));
        }
    }
}
