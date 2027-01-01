package de.vptr.nucleus.app;

import static de.vptr.nucleus.app.AptDocuments.byHash;
import static de.vptr.nucleus.app.AptDocuments.publishSuite;
import static de.vptr.nucleus.app.AptDocuments.stanza;
import static de.vptr.nucleus.app.RepositoryUpstream.gzip;
import static de.vptr.nucleus.app.RepositoryUpstream.packageName;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.app.fill.Capture;
import de.vptr.nucleus.app.store.IndexTables;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

/**
 * apt repositories from the request to the upstream and back. First uses and listed digests stay in the shared
 * database, so each test has suites and packages of its own; those that the configuration denies are always published
 * alike.
 */
@QuarkusTest
@WithTestResource(value = RepositoryUpstream.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AptEndpointTest extends RepositoryTests {

    private static final byte[] CONTENT = "the content of a package".getBytes(US_ASCII);
    private static final String INDEX = "main/binary-amd64/Packages.gz";
    private static final String DENIED_VERSION = "pool/one-version_1.0+b~1_amd64.deb";
    private static final String DENIED_PACKAGE = "pool/denied-package_2.0_all.deb";

    /** A package and the suite whose index lists it. Not a record, which would compare its arrays by identity. */
    private static final class Suite {

        /** Of the hashes in the {@code InRelease}. */
        final DigestAlgorithm algorithm;
        /** The directory of the suite below the repository, ending in a slash. */
        final String directory;
        /** The package's path below the repository. */
        final String deb;
        /** The suite's {@code InRelease}. */
        final byte[] release;
        /** Its {@code Packages.gz}. */
        final byte[] index;

        Suite(final DigestAlgorithm algorithm, final String directory, final String deb, final byte[] release,
                final byte[] index) {
            this.algorithm = algorithm;
            this.directory = directory;
            this.deb = deb;
            this.release = release;
            this.index = index;
        }

        String named() {
            return "/apt/" + this.directory + INDEX;
        }

        String hashed() {
            return "/apt/" + this.directory + byHash(this.algorithm, INDEX, this.index);
        }
    }

    /** A suite of its own that lists a package of its own with this content, which the mirror has. */
    private Suite publish(final byte[] content) {
        return this.publish(DigestAlgorithm.SHA256, content);
    }

    /** The same, whose {@code InRelease} gives hashes of this algorithm alone. */
    private Suite publish(final DigestAlgorithm algorithm, final byte[] content) {
        final var name = packageName();
        final var deb = "pool/" + name + "/" + name + "_1.0_all.deb";
        this.upstream.publish("/apt/" + deb, content);
        return this.listing(algorithm, deb, content);
    }

    /** A suite of its own whose index lists this file with the digest of this content. */
    private Suite listing(final String deb, final byte[] content) {
        return this.listing(DigestAlgorithm.SHA256, deb, content);
    }

    private Suite listing(final DigestAlgorithm algorithm, final String deb, final byte[] content) {
        final var suite = "dists/" + packageName() + "/";
        final var index = gzip(stanza(deb, content).getBytes(US_ASCII));
        return new Suite(algorithm, suite, deb,
                publishSuite(this.upstream, algorithm, "apt/" + suite, Map.of(INDEX, index)), index);
    }

    @ParameterizedTest
    @EnumSource(names = { "SHA256", "SHA512" })
    void servesTheChainByHashAndByNameWithOneDownloadForBoth(final DigestAlgorithm algorithm) throws IOException {
        final var suite = this.publish(algorithm, CONTENT);
        final var client = this.connect();
        client.request("GET", "/apt/" + suite.directory + "InRelease");
        final var release = client.response();
        assertContent(suite.release, release);
        assertEquals("text/plain", release.headers().get("content-type"));
        client.request("GET", suite.hashed());
        assertContent(suite.index, client.response());
        client.request("GET", suite.named());
        assertContent(suite.index, client.response());
        client.request("GET", "/apt/" + suite.deb);
        client.response().assertComplete(CONTENT);
        assertEquals(List.of("/apt/" + suite.directory + "InRelease", suite.hashed(), "/apt/" + suite.deb),
                this.upstream.paths());
    }

    @ParameterizedTest
    @EnumSource(names = { "SHA256", "SHA512" })
    void recordsAnIndexThatIsAskedForByName(final DigestAlgorithm algorithm) throws IOException, SQLException {
        final var suite = this.publish(algorithm, CONTENT);
        final var client = this.connect();
        client.request("GET", suite.named());
        assertContent(suite.index, client.response());
        client.request("GET", suite.hashed());
        assertContent(suite.index, client.response());
        client.request("GET", "/apt/" + suite.deb);
        client.response().assertComplete(CONTENT);

        assertEquals(List.of("/apt/" + suite.directory + "InRelease", suite.named(), "/apt/" + suite.deb),
                this.upstream.paths());
        assertFalse(this.cached().stream().anyMatch(path -> path.endsWith("/unverified")));
    }

    @Test
    void passesOtherIndexOnByNameAndByHashWithoutReadingIt() throws IOException, SQLException {
        final var suite = "dists/" + packageName() + "/";
        final var name = "main/i18n/Translation-en.bz2";
        final var translation = ("BZh91AY" + packageName()).getBytes(US_ASCII);
        publishSuite(this.upstream, "apt/" + suite, Map.of(name, translation));
        final var client = this.connect();
        client.request("GET", "/apt/" + suite + name);
        assertContent(translation, client.response());
        client.request("GET", "/apt/" + suite + byHash(name, translation));
        assertContent(translation, client.response());

        assertEquals(0, this.count("SELECT count(*) FROM listing WHERE path LIKE ?", suite + "%"));
    }

    /** In a flat repository a file name is relative to the directory of the suite. */
    @ParameterizedTest
    @EnumSource(names = { "SHA256", "SHA512" })
    void checksThePackagesOfFlatRepository(final DigestAlgorithm algorithm) throws IOException, SQLException {
        final var directory = "flat-" + packageName() + "/";
        final var name = packageName();
        final var deb = name + "_1.0_all.deb";
        final var index = stanza("./" + deb, CONTENT).getBytes(US_ASCII);
        publishSuite(this.upstream, algorithm, "apt/" + directory, Map.of("Packages", index));
        this.upstream.publish("/apt/" + directory + deb, CONTENT);
        final var client = this.connect();
        client.request("GET", "/apt/" + directory + "Packages");
        assertContent(index, client.response());
        client.request("GET", "/apt/" + directory + deb);
        client.response().assertComplete(CONTENT);

        assertTrue(this.cached().contains(name + "/1.0/-/" + directory + deb), () -> "not checked");
    }

    @Test
    void servesStoredPackageWithoutItsRecordAndUpstream() throws IOException, SQLException {
        final var suite = this.downloadedAndForgotten();
        final var client = this.connect();
        this.upstream.reset();
        this.upstream.refuse("/apt/" + suite.deb, 503);

        client.request("GET", "/apt/" + suite.deb);
        client.response().assertVerified(CONTENT);
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void refusesWrongPackageAndTakesTheRightOneAfterwards() throws IOException {
        final var suite = this.publish(CONTENT);
        final var wrong = CONTENT.clone();
        wrong[0]++;
        this.upstream.publish("/apt/" + suite.deb, wrong);
        final var client = this.connect();
        client.request("GET", suite.hashed());
        client.response();

        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/apt/" + suite.deb);
        this.awaitLine("WARN Security event");

        this.upstream.publish("/apt/" + suite.deb, CONTENT);
        client.request("GET", "/apt/" + suite.deb);
        client.response().assertComplete(CONTENT);
    }

    @Test
    void servesUnlistedPackageUncheckedUntilItsIndexPassed() throws IOException, SQLException {
        final var suite = this.publish(CONTENT);
        final var path = "/apt/" + suite.deb;
        final var other = "other content".getBytes(US_ASCII);
        this.upstream.publish(path, other);
        final var client = this.connect();
        client.request("GET", path);
        client.response().assertComplete(other);
        client.request("GET", path);
        client.response().assertComplete(other);
        assertEquals(List.of(path), this.upstream.paths());
        assertTrue(this.cached().getFirst().endsWith(suite.deb + "/unverified"), () -> "no key of its own");
        assertEquals(0, this.firstUses(suite.deb));

        this.upstream.publish(path, CONTENT);
        try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
            assertEquals(1,
                    statement.executeUpdate("UPDATE cache_entry SET fetched_at = fetched_at - INTERVAL '11 minutes'"));
        }
        this.upstream.forgetRequests();
        client.request("GET", path);
        client.response().assertComplete(CONTENT);
        assertEquals(List.of(path), this.upstream.paths());

        client.request("GET", suite.hashed());
        client.response();
        this.upstream.forgetRequests();
        client.request("GET", path);
        client.response().assertComplete(CONTENT);
        assertEquals(List.of(path), this.upstream.paths());
        assertEquals(1, this.firstUses(suite.deb));
    }

    /** As after the database was emptied, or where the recording failed. */
    @Test
    void recordsStoredIndexThatIsNotOnRecord() throws IOException, SQLException {
        final var suite = this.publish(CONTENT);
        final var client = this.connect();
        client.request("GET", suite.hashed());
        client.response();
        this.forgetRecords(suite);
        this.upstream.forgetRequests();

        client.request("GET", suite.hashed());
        assertContent(suite.index, client.response());
        client.request("GET", "/apt/" + suite.deb);
        client.response().assertComplete(CONTENT);
        assertEquals(List.of("/apt/" + suite.deb), this.upstream.paths());
        assertEquals(1, this.firstUses(suite.deb));
    }

    @Test
    void keepsTheGenuineDigestBesideForgedOne() throws IOException {
        final var genuine = this.publish(CONTENT);
        final var forged = this.listing(genuine.deb, "forged".getBytes(US_ASCII));
        final var client = this.connect();
        client.request("GET", genuine.hashed());
        client.response();
        client.request("GET", forged.hashed());
        client.response();

        client.request("GET", "/apt/" + genuine.deb);
        client.response().assertComplete(CONTENT);
    }

    /** An upstream that has moved on is no security event, another hash of the same length is one. */
    @ParameterizedTest
    @CsvSource({ "SHA256, true", "SHA256, false", "SHA512, true", "SHA512, false" })
    void refusesNamedIndexThatInReleaseDoesNotVouchFor(final DigestAlgorithm algorithm, final boolean longer)
            throws IOException {
        final var suite = this.publish(algorithm, CONTENT);
        final var changed = Arrays.copyOf(suite.index, suite.index.length + (longer ? 1 : 0));
        changed[0]++;
        this.upstream.publish(suite.named(), changed);

        this.assertRefused("HTTP/1.1 502 Bad Gateway", suite.named());
        final var line = this.awaitLine(longer ? "WARN No content" : "WARN Security event");
        assertEquals(longer, line.contains("the index has moved on"), line);
    }

    @Test
    void asksForNothingByNameThatInReleaseDoesNotList() throws IOException {
        final var suite = this.publish(CONTENT);

        this.assertRefused("HTTP/1.1 404 Not Found", "/apt/" + suite.directory + "main/binary-arm64/Packages.gz");
        assertEquals(List.of("/apt/" + suite.directory + "InRelease"), this.upstream.paths());
    }

    @Test
    void asksForNoIndexWhereThereIsNoInRelease() throws IOException {
        final var suite = "dists/" + packageName() + "/";

        this.assertRefused("HTTP/1.1 404 Not Found", "/apt/" + suite + INDEX);
        assertEquals(List.of("/apt/" + suite + "InRelease"), this.upstream.paths());
    }

    /** An index in bzip2 and index patches, by name and by hash, none of which tells nucleus of any package. */
    @ParameterizedTest
    @ValueSource(
            strings = { "main/binary-amd64/Packages.bz2", "main/binary-amd64/Packages.diff/Index",
                    "main/binary-amd64/Packages.diff/by-hash/SHA256/"
                            + "0000000000000000000000000000000000000000000000000000000000000000",
                    "main/binary-amd64/" })
    void servesNeitherBzip2NorPatchesByName(final String name) throws IOException {
        final var suite = this.publish(CONTENT);

        this.assertRefused("HTTP/1.1 404 Not Found", "/apt/" + suite.directory + name);
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void servesNoBzip2ByItsHash() throws IOException, SQLException {
        final var packed = ("BZh91AY" + packageName()).getBytes(US_ASCII);
        final var path = "/apt/dists/" + packageName() + "/" + byHash("main/binary-amd64/Packages.bz2", packed);
        this.upstream.publish(path, packed);

        this.assertRefused("HTTP/1.1 404 Not Found", path);
        this.assertRefused("HTTP/1.1 404 Not Found", path);
        assertEquals(List.of(path), this.upstream.paths());
        assertEquals(1, this.cached().size());
        assertEquals(List.of(), this.log.entries().stream().filter(line -> line.startsWith("WARN")).toList());
    }

    /** In a flat repository any index by its hash may be a {@code Packages}. */
    @Test
    void findsNoStoredTranslationInBzip2OfFlatRepositoryByItsHash() throws IOException {
        final var directory = "flat-" + packageName() + "/";
        final var translation = ("BZh91AY" + packageName()).getBytes(US_ASCII);
        publishSuite(this.upstream, "apt/" + directory, Map.of("Translation-en.bz2", translation));
        final var client = this.connect();
        client.request("GET", "/apt/" + directory + "Translation-en.bz2");
        assertContent(translation, client.response());

        this.assertRefused("HTTP/1.1 404 Not Found", "/apt/" + directory + byHash("Translation-en.bz2", translation));
    }

    /** apt asks by name after a 404 by hash, and another client asks the other way round. */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void servesIndexAfterTheMirrorLackedItsOtherPath(final boolean byHash) throws IOException {
        final var suite = this.publish(CONTENT);
        final var missing = byHash ? suite.hashed() : suite.named();
        this.upstream.refuse(missing, 404);

        this.assertRefused("HTTP/1.1 404 Not Found", missing);
        final var client = this.connect();
        client.request("GET", byHash ? suite.named() : suite.hashed());
        assertContent(suite.index, client.response());
    }

    @Test
    void refusesWebPageForIndexByHash() throws IOException {
        final var suite = this.publish(CONTENT);
        this.upstream.publish(suite.hashed(), "<html>Sign in</html>".getBytes(US_ASCII), "text/html");

        this.assertRefused("HTTP/1.1 502 Bad Gateway", suite.hashed());
        this.awaitLine("WARN Security event");
    }

    /** Without the lists, the first use still says which bytes a package has. */
    @Test
    void refusesOtherBytesOfPackageWithFirstUseAfterTheRecordsWereEmptied() throws IOException, SQLException {
        final var suite = this.downloadedAndForgotten();
        IndexTables.update(this.dataSource, "DELETE FROM cache_entry WHERE path LIKE ?", "%" + suite.deb);
        final var other = CONTENT.clone();
        other[0]++;
        this.upstream.publish("/apt/" + suite.deb, other);

        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/apt/" + suite.deb);
        this.awaitLine("WARN Security event");
    }

    @Test
    void refusesIndexThatCannotBeReadAndRecordsNothing() throws IOException, SQLException {
        final var whole = gzip(stanza("pool/a_1_all.deb", CONTENT).getBytes(US_ASCII));
        final var cut = Arrays.copyOf(whole, whole.length - 4);
        final var suite = "dists/" + packageName() + "/";
        publishSuite(this.upstream, "apt/" + suite, Map.of(INDEX, cut));

        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/apt/" + suite + byHash(INDEX, cut));
        final var line = this.awaitLine("WARN Security event");
        this.log.entries().clear();
        this.assertRefused("HTTP/1.1 502 Bad Gateway", "/apt/" + suite + byHash(INDEX, cut));
        assertEquals(line, this.awaitLine("WARN Security event"));
        assertEquals(0, this.count("SELECT count(*) FROM listing WHERE path LIKE ?", suite + "%"));
    }

    /** A denied version and a denied package, in each spelling that is accepted, in two directories. */
    @ParameterizedTest
    @ValueSource(strings = { "/apt/pool/one-version_1.0+b~1_amd64.deb", "/apt/pool/one-version_1.0%2bb~1_amd64.deb",
            "/apt/pool/one-version_1.0%2Bb%7e1_amd64.deb", "/apt/pool/one%2Dversion%5F1.0+b%7E1_amd64.deb?a=b",
            "/apt/other/one-version_1.0+b~1_amd64.deb", "/apt/pool/denied-package_2.0_all.deb",
            "/a%70t/other/denied%2dpackage_2.0_all.deb" })
    void refusesDeniedPackageAndAsksNoUpstream(final String path) throws IOException {
        this.upstream.publish("/apt/" + DENIED_VERSION, CONTENT);
        this.upstream.publish("/apt/" + DENIED_PACKAGE, CONTENT);
        this.assertDenied(path);

        final var version = this.listing(DENIED_VERSION, CONTENT);
        final var whole = this.listing(DENIED_PACKAGE, CONTENT);
        final var client = this.connect();
        for (final var suite : List.of(version, whole)) {
            client.request("GET", suite.hashed());
            assertContent(suite.index, client.response());
        }
        this.upstream.forgetRequests();
        this.assertDenied(path);
    }

    /** The first HEAD of an index records it, as a GET does. */
    @Test
    void answersHead() throws IOException, SQLException {
        final var suite = this.publish(CONTENT);
        final var client = this.connect();
        client.request("HEAD", "/apt/" + suite.directory + "InRelease");
        final var head = client.head();
        assertEquals("HTTP/1.1 200 OK", head.status());
        assertEquals("text/plain", head.headers().get("content-type"));
        assertEquals(Integer.toString(suite.release.length), head.headers().get("content-length"));
        client.request("HEAD", suite.hashed());
        assertHeadOf(suite.index, client.head());
        client.request("HEAD", "/apt/" + suite.deb);
        assertHeadOf(CONTENT, client.head());
        client.request("GET", "/apt/" + suite.deb);
        client.response().assertComplete(CONTENT);
        // Only a checked package claims a first use, so the HEAD of the index put it on record.
        assertEquals(1, this.firstUses(suite.deb));
    }

    /** Also for what is stored by then. */
    @Test
    void asksForTokenBeforeAnythingIsLookedUp() throws IOException {
        final var directory = "flat-" + packageName() + "/";
        final var index = stanza("a_1_all.deb", CONTENT).getBytes(US_ASCII);
        final var release = publishSuite(this.upstream, "apt-restricted/" + directory, Map.of("Packages", index));
        final var path = "/apt-restricted/" + directory + "InRelease";
        this.assertUnauthorized(path);
        assertEquals(List.of(), this.upstream.paths());

        final var client = this.connect();
        client.request("GET", path, AccessTest.basic(this.upstream.valid));
        assertContent(release, AccessTest.restricted(client.response()));
        this.upstream.forgetRequests();
        this.assertUnauthorized(path);
        this.assertUnauthorized("/apt-restricted/" + directory + "Packages");
        this.assertUnauthorized("/apt-restricted/" + directory + "a_1_all.deb");
        assertEquals(List.of(), this.upstream.paths());
    }

    @Test
    void refusesWebPageAsInReleaseAndStoresNothing() throws IOException, SQLException {
        final var path = "/apt/dists/" + packageName() + "/InRelease";
        this.upstream.publish(path, "<html>Sign in</html>".getBytes(US_ASCII), "text/html");

        this.assertRefused("HTTP/1.1 502 Bad Gateway", path);
        assertEquals(List.of(), this.cached());
    }

    /** With a table gone, first the one of the lists and then the one of their digests. */
    @ParameterizedTest
    @ValueSource(strings = { "listing", "listed_digest" })
    void refusesWhereTheRecordsCannotBeReadOrWritten(final String table) throws IOException, SQLException {
        final var suite = this.publish(CONTENT);
        this.rename(table, table + "_away");
        try {
            this.assertRefused("HTTP/1.1 502 Bad Gateway", suite.hashed());
            this.awaitLine("WARN No content");
            if ("listed_digest".equals(table)) {
                this.log.entries().clear();
                this.assertRefused("HTTP/1.1 502 Bad Gateway", "/apt/" + suite.deb);
                this.awaitLine("WARN No content");
            }
        } finally {
            this.rename(table + "_away", table);
        }
    }

    @Test
    void findsNoUnlistedPackageThatTheMirrorLacks() throws IOException {
        this.assertRefused("HTTP/1.1 404 Not Found", "/apt/pool/" + packageName() + "_1_all.deb");
    }

    private void assertUnauthorized(final String path) throws IOException {
        final var client = this.connect();
        client.request("GET", path);
        assertEquals("HTTP/1.1 401 Unauthorized", client.response().status());
    }

    /** A 200 with the whole content, whatever its header fields say beside that. */
    private static void assertContent(final byte[] content, final Capture response) {
        assertEquals("HTTP/1.1 200 OK", response.status());
        assertArrayEquals(content, response.body().getBytes(ISO_8859_1));
    }

    /** A suite whose checked package is stored, with its first use, and whose records are gone again. */
    private Suite downloadedAndForgotten() throws IOException, SQLException {
        final var suite = this.publish(CONTENT);
        final var client = this.connect();
        client.request("GET", suite.hashed());
        client.response();
        client.request("GET", "/apt/" + suite.deb);
        client.response().assertComplete(CONTENT);
        this.forgetRecords(suite);
        return suite;
    }

    private void forgetRecords(final Suite suite) throws SQLException {
        IndexTables.update(this.dataSource, "DELETE FROM listing WHERE path LIKE ?", suite.directory + "%");
        IndexTables.update(this.dataSource, "DELETE FROM listed_digest WHERE path LIKE ?", "%" + suite.deb);
    }

    private void rename(final String from, final String to) throws SQLException {
        try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + from + " RENAME TO " + to);
        }
    }

    private int firstUses(final String deb) throws SQLException {
        return this.count("SELECT count(*) FROM first_use WHERE path LIKE ?", "%" + deb);
    }

    private int count(final String sql, final String like) throws SQLException {
        try (var connection = this.dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, like);
            try (var result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : fail("no row");
            }
        }
    }
}
