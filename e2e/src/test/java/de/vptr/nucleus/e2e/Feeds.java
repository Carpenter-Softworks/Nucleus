package de.vptr.nucleus.e2e;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.GZIPOutputStream;

/**
 * NVD's data feeds as dependency-check asks for them, with content that no other test has: the feed of each year since
 * 2002 and the modified feed, each with its {@code .meta}. Every feed holds one CVE. A large feed also holds random
 * content that dependency-check does not import, so that it stays above the 64 KiB up to which nucleus verifies before
 * it answers. The upstream sends the others whole, except under {@link Behaviour#MOVED}.
 */
final class Feeds {

    private static final int FIRST_YEAR = 2002;

    /** dependency-check asks for the year that has begun anywhere on earth. */
    private static final ZoneOffset EARLIEST = ZoneOffset.ofHours(14);

    private static final int PADDING = 96 * 1024;

    private static final String PREFIX = "nvdcve-2.0-";

    /** The date of every feed: the time they were made, which dependency-check takes for recent. */
    private final String date = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    private final Map<String, byte[]> files = new HashMap<>();
    private final List<String> names = new ArrayList<>();
    private final Map<String, String> cves = new HashMap<>();
    private final List<String> large;

    /** Every feed is large. */
    Feeds() {
        this(Integer.MAX_VALUE);
    }

    /**
     * Takes how many feeds are large. These are the first of {@link #names}, the oldest years: dependency-check asks
     * for the feeds in this order, so an update of an empty database certainly asks for the first of them.
     */
    Feeds(final int largeFeeds) {
        final var lastYear = OffsetDateTime.now(EARLIEST).getYear();
        for (var year = FIRST_YEAR; year <= lastYear; year++) {
            this.add(Integer.toString(year), year, largeFeeds);
        }
        this.add("modified", lastYear, largeFeeds);
        this.large = List.copyOf(this.names.subList(0, Math.min(largeFeeds, this.names.size())));
    }

    /** Returns the names of the feeds, without their {@code .meta}. */
    List<String> names() {
        return List.copyOf(this.names);
    }

    /** Returns the names of the large feeds. */
    List<String> large() {
        return this.large;
    }

    /** Returns the name of the {@code .meta} beside a feed. */
    static String meta(final String feed) {
        return feed.replace(".json.gz", ".meta");
    }

    /** Returns every feed and {@code .meta} by its name. */
    Map<String, byte[]> files() {
        return Map.copyOf(this.files);
    }

    /** Returns the path under which nucleus caches a feed. */
    String cachedPath(final String feed) {
        return feed + "/" + this.date;
    }

    /** Returns the ID of the CVE in a feed. */
    String cve(final String feed) {
        return Objects.requireNonNull(this.cves.get(feed), feed);
    }

    /** Returns the IDs of the CVEs in the feeds. */
    Set<String> cves() {
        return Set.copyOf(this.cves.values());
    }

    private void add(final String feed, final int year, final int largeFeeds) {
        // Seven digits: no two feeds of a run share one in practice.
        final var cve = "CVE-" + year + "-" + ThreadLocalRandom.current().nextInt(1_000_000, 10_000_000);
        final var padding = new byte[this.names.size() < largeFeeds ? PADDING : 0];
        new Random().nextBytes(padding);
        // The least that dependency-check imports. It keeps the English description, and a CVE only if it names an
        // application. The other description is the padding.
        final var json = """
                {"vulnerabilities":[{"cve":{"id":"%s",
                "descriptions":[{"lang":"en","value":"probe"},{"lang":"es","value":"%s"}],
                "configurations":[{"nodes":[{"cpeMatch":[
                {"vulnerable":true,"criteria":"cpe:2.3:a:probe:probe:1.0:*:*:*:*:*:*:*"}]}]}]}}]}
                """.formatted(cve, Base64.getEncoder().encodeToString(padding)).getBytes(StandardCharsets.US_ASCII);
        final var packed = gzip(json);
        final var name = PREFIX + feed + ".json.gz";
        this.names.add(name);
        this.cves.put(name, cve);
        this.files.put(name, packed);
        this.files.put(meta(name),
                "lastModifiedDate:%s\r\nsize:%d\r\nzipSize:%d\r\ngzSize:%d\r\nsha256:%s\r\n".formatted(this.date,
                        json.length, packed.length, packed.length, Library.checksum("SHA-256", json))
                        .getBytes(StandardCharsets.US_ASCII));
    }

    /** One member without optional header fields, as NVD's feeds are. */
    private static byte[] gzip(final byte[] content) {
        final var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write(content);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }
}
