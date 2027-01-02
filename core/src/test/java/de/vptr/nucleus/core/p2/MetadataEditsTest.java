package de.vptr.nucleus.core.p2;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Format;
import de.vptr.nucleus.core.config.Freshness;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.parse.RewrittenXml;

class MetadataEditsTest {

    private static final String OWN = "https://cache.example.org/own/";
    private static final String OTHER = "https://cache.example.org/other/";
    private static final String DECLARATION = "<?xml version='1.0' encoding='UTF-8'?>\n";

    private static final Repository OWN_REPOSITORY =
            repository("own", OWN, "https://download.example.org/releases/latest/");

    private static final Locations LOCATIONS = new Locations(OWN_REPOSITORY,
            List.of(OWN_REPOSITORY, repository("other", OTHER, "https://download.example.org/releases/")));

    private final List<String> reports = new ArrayList<>();
    private final MetadataEdits edits = new MetadataEdits(LOCATIONS, "nested/", this.reports::add);

    /** A p2 repository with one upstream, which is all that the edits can tell apart. */
    private static Repository repository(final String name, final String publicUrl, final String upstream) {
        final var url = URI.create(upstream);
        final var mirrors = List.of(
                new Upstream(url, Optional.empty(), Set.of(), Set.of(), List.of(), List.of(), url.getRawAuthority()));
        return new Repository(name, Format.P2, URI.create(publicUrl), Set.of(Repository.ANONYMOUS), mirrors,
                Optional.empty(), new Freshness(Duration.ofMinutes(1), Duration.ofDays(1), true), Set.of(),
                Optional.empty());
    }

    private String rewritten(final String document) throws IOException {
        try (var stream = new RewrittenXml(new ByteArrayInputStream(document.getBytes(UTF_8)), this.edits)) {
            return new String(stream.readAllBytes(), UTF_8);
        }
    }

    /** Documents are written with single quotes here, and nucleus writes double ones. */
    private void assertRewritten(final String expected, final String document) throws IOException {
        assertEquals(DECLARATION + expected.replace('\'', '"'), this.rewritten(document));
    }

    private static String inRoot(final String content) {
        return "<repository>" + content + "</repository>";
    }

    @Test
    void mapsLocationsOfCompositeChildren() throws IOException {
        this.assertRewritten(
                inRoot("<children size='4'><child location='" + OWN + "nested/a/'/><child location='" + OTHER
                        + "x/'/><child location='" + OWN + "-/outside/elsewhere.example.com/'/><child location='" + OWN
                        + "-/outside/no-host/'/></children>"),
                inRoot("<children size='4'><child location='a'/><child location=' ../../x '/>"
                        + "<child location='https://elsewhere.example.com/p2'/><child location='a b'/></children>"));
        assertEquals(List.of(), this.reports);
    }

    @Test
    void mapsChildInsideChild() throws IOException {
        this.assertRewritten(
                inRoot("<child location='" + OWN + "nested/a/'><child location='" + OWN + "nested/b/'/></child>"),
                inRoot("<child location='a'><child location='b'/></child>"));
    }

    @Test
    void mapsReferenceWithBothAttributesCovered() throws IOException {
        this.assertRewritten(inRoot("<repository uri='" + OWN + "nested/a/' type='0' url='" + OTHER + "x/'/>"),
                inRoot("<repository uri='a' type='0' url='https://download.example.org/releases/x'/>"));
        assertEquals(List.of(), this.reports);
    }

    @ParameterizedTest
    @ValueSource(strings = { "uri", "url" })
    void mapsReferenceWithOneAttribute(final String name) throws IOException {
        this.assertRewritten(inRoot("<references><repository " + name + "='" + OWN + "nested/a/'/></references>"),
                inRoot("<references><repository " + name + "='a'/></references>"));
    }

    @ParameterizedTest
    @CsvSource({ "a, https://first.example.com/x", "https://first.example.com/x, a",
            "https://first.example.com/x, https://second.example.com/x" })
    void leavesOutReferenceThatIsNotCovered(final String uri, final String url) throws IOException {
        this.assertRewritten(inRoot("<after/>"),
                inRoot("<repository uri='" + uri + "' url='" + url + "'><inside/></repository><after/>"));
        assertEquals(List.of("a reference to first.example.com"), this.reports);
    }

    @Test
    void reportsReferenceWithoutHost() throws IOException {
        this.assertRewritten("<repository/>", inRoot("<repository url='file:/a'/>"));
        assertEquals(List.of("a reference that names no host"), this.reports);
    }

    @Test
    void reportsSameReferenceOnce() throws IOException {
        final var reference = "<repository uri='https://elsewhere.example.com/'/>";
        this.assertRewritten("<repository/>", inRoot(reference + reference));
        assertEquals(List.of("a reference to elsewhere.example.com"), this.reports);
    }

    @ParameterizedTest
    @ValueSource(strings = { "p2.mirrorsURL", "p2.mirrorsBaseURL", "p2.statsURI", "artifact.reference",
            "p2.blobstore.name", " &#9;p2.statsURI&#10; " })
    void leavesOutPropertyWithoutReport(final String name) throws IOException {
        this.assertRewritten(inRoot("<after/>"),
                inRoot("<property name='" + name + "' value='x'><inside/></property><after/>"));
        assertEquals(List.of(), this.reports);
    }

    @ParameterizedTest
    @ValueSource(strings = { "<property name='p2.mirrorsUrl' value='x'/>", "<property name='p2.statsURI2'/>",
            "<property value='p2.statsURI'/>", "<Property name='p2.statsURI'/>",
            "<Child location='https://elsewhere.example.com/'/>", "<child url='a'/>",
            "<Repository uri='https://elsewhere.example.com/'/>", "<repository location='a'/>",
            "<Rule output='file:/a'/>" })
    void keepsWhatNoRuleNames(final String element) throws IOException {
        this.assertRewritten(inRoot(element), inRoot(element));
        assertEquals(List.of(), this.reports);
    }

    @ParameterizedTest
    @ValueSource(strings = { "${repoUrl}/plugins/${id}_${version}.jar", "${REPOURL}/", " ${repoUrl}/a " })
    void keepsMappingRuleBelowTheRepository(final String output) throws IOException {
        final var document = inRoot("<rule filter='f' output='" + output + "'/>");
        this.assertRewritten(document, document);
        assertEquals(List.of(), this.reports);
    }

    @ParameterizedTest
    @CsvSource({ "output='${repoUrl}', that names no host", "output='${repoUrl}plugins/a', that names no host",
            "output='${other}/a', that names no host", "output='http://host.example.com/a', to host.example.com",
            "output='https://host.example.com/${id}_${version}.jar', to host.example.com",
            "output='https://host${id}.example.com/a', that names no host",
            "output='file:/a/${id}', that names no host", "output='mvn:group/${id}', that names no host",
            "output='', that names no host", "filter='f', that names no host",
            "output='plugins/a_${version}.jar', that names no host", "output='/plugins/a', that names no host",
            "output='//host.example.com/a', to host.example.com",
            "output='https://download.example.org/releases/latest/a', to download.example.org" })
    void leavesOutOtherMappingRule(final String attribute, final String report) throws IOException {
        this.assertRewritten(inRoot("<after/>"), inRoot("<rule " + attribute + "><inside/></rule><after/>"));
        assertEquals(List.of("a mapping rule " + report), this.reports);
    }

    /** At the limit each is resolved: two are covered, and the rule names its host. One above, each names nothing. */
    @Test
    void resolvesNoLocationAboveTheLimit() throws IOException {
        final var covered = "a/../".repeat(1638) + "xy";
        final var host = "https://host.example.com/";
        // Of an output, what ends in the last slash before the variable is resolved.
        final var output = host + "a".repeat(8192 - host.length() - "/".length());
        final var document = "<child location='%s'/><repository uri='%s'/><rule output='%s/${id}'/>";

        this.assertRewritten(
                inRoot("<child location='" + OWN + "nested/xy/'/><repository uri='" + OWN + "nested/xy/'/>"),
                inRoot(document.formatted(covered, covered, output)));
        assertEquals(List.of("a mapping rule to host.example.com"), this.reports);

        this.reports.clear();
        this.assertRewritten(inRoot("<child location='" + OWN + "-/outside/no-host/'/>"),
                inRoot(document.formatted(covered + "z", covered + "z", output + "a")));
        assertEquals(List.of("a reference that names no host", "a mapping rule that names no host"), this.reports);
    }

    @ParameterizedTest
    @ValueSource(strings = { "<a:repository/>", "<repository><a:b/></repository>", "<repository a:b='c'/>",
            "<repository xmlns:x='u'/>", "<other a:b='c'/>",
            "<repository><property p:q='r' name='p2.statsURI'/></repository>",
            "<repository><rule a:output='b'/></repository>", "<repository><repository x:uri='a'/></repository>" })
    void refusesNameWithPrefix(final String document) {
        final var refused = assertThrows(RefusedContentException.class, () -> this.rewritten(document));
        assertEquals("A name with a prefix, which is not read", refused.getMessage());
        assertEquals(List.of(), this.reports);
    }

    @ParameterizedTest
    @ValueSource(strings = { "<project/>", "<Repository/>", "<child location='a'/>" })
    void refusesOtherRoot(final String document) {
        final var refused = assertThrows(RefusedContentException.class, () -> this.rewritten(document));
        assertEquals("The document is not a p2 repository", refused.getMessage());
    }

    @Test
    void keepsRootAsItIs() throws IOException {
        final var document = "<repository xmlns='u' name='n' uri='https://elsewhere.example.com/'/>";
        this.assertRewritten(document, document);
    }

    @ParameterizedTest
    @ValueSource(ints = { 20, 21, 22 })
    void listsTwentyHosts(final int hosts) throws IOException {
        final var references = IntStream.range(0, hosts)
                .mapToObj(i -> "<repository uri='https://h" + i + ".example.com/'/>").collect(Collectors.joining());
        // The first one again, which adds nothing.
        this.assertRewritten("<repository/>", inRoot(references + "<repository uri='https://h0.example.com/'/>"));
        final var expected = new ArrayList<>(IntStream.range(0, Math.min(hosts, 20))
                .mapToObj(i -> "a reference to h" + i + ".example.com").toList());
        if (hosts > 20) {
            expected.add("more, which are not listed");
        }
        assertEquals(expected, this.reports);
    }

    @Test
    void reportsInOrderOfDocument() throws IOException {
        this.rewritten(inRoot("<rule output='http://b.example.com/'/><repository uri='//a.example.com/'/>"));
        assertEquals(List.of("a mapping rule to b.example.com", "a reference to a.example.com"), this.reports);
    }

    @Test
    void returnsEqualMapWhereNothingChanges() throws IOException {
        final var attributes = Collections.unmodifiableMap(Map.of("name", "n", "output", "${repoUrl}/a"));
        for (final var name : List.of("child", "repository", "property", "rule", "unit")) {
            assertEquals(attributes, this.edits.edit(name, 2, attributes).orElseThrow());
        }
        assertEquals(attributes, this.edits.edit("repository", 1, attributes).orElseThrow());
    }

    @Test
    void quotesNothingButHosts() throws IOException {
        final var out = this.rewritten(inRoot("<repository uri='https://marker@a.example.com/marker?marker#marker'"
                + " url='marker' name='marker'/><repository uri='marker marker'/>"
                + "<rule filter='marker' output='https://b.example.com/marker/${marker}'/>"
                + "<rule output='marker:marker'/><property name='p2.statsURI' value='marker'>marker</property>"));
        assertFalse(out.contains("marker"));
        assertEquals(List.of("a reference to a.example.com", "a reference that names no host",
                "a mapping rule to b.example.com", "a mapping rule that names no host"), this.reports);
        for (final var document : List.of("<marker value='marker'/>", "<repository marker:marker='marker'/>")) {
            final var refused = assertThrows(RefusedContentException.class, () -> this.rewritten(document));
            assertFalse(String.valueOf(refused.getMessage()).contains("marker"));
        }
    }
}
