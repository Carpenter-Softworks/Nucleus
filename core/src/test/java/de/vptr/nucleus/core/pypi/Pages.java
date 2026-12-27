package de.vptr.nucleus.core.pypi;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.junit.jupiter.params.provider.Arguments;

/** What the tests of the pages share. */
final class Pages {

    static final URI PUBLIC_URL = URI.create("https://nucleus.example.org/pypi/");

    /** An entry that every page keeps. */
    static final String KEPT = "{\"filename\":\"kept-1.0.tar.gz\"}";

    /** Entries without a file name in the grammar. */
    private static final List<String> LEFT_OUT = List.of("{}", "{\"url\":\"x\"}", "{\"filename\":1}",
            "{\"filename\":null}", "{\"filename\":[\"a.whl\"]}", "{\"filename\":{\"a\":\"a.whl\"}}",
            "{\"filename\":\"a-py27,py36.whl\"}", "{\"filename\":\"a.whl.metadata\"}",
            "{\"filename\":\"a.whl\",\"filename\":\"a,b.whl\"}", "{\"filename\":\"a.whl\",\"filename\":false}");

    /** A page whose {@code files} holds these entries. */
    static String page(final String... entries) {
        return "{\"files\":[" + String.join(",", entries) + "]}";
    }

    /** Each entry that is left out, as the first, a middle, the last and the only one; and how many are kept. */
    static Stream<Arguments> leftOut() {
        return LEFT_OUT.stream()
                .flatMap(entry -> Stream.of(Arguments.of(page(entry, KEPT, KEPT), 2),
                        Arguments.of(page(KEPT, entry, KEPT), 2), Arguments.of(page(KEPT, KEPT, entry), 2),
                        Arguments.of(page(entry), 0)));
    }

    /** Pages whose {@code files} is not a list of entries. */
    static List<String> noListOfFiles() {
        final var pages = new ArrayList<String>();
        for (final var files : List.of("{}", "{\"a\":{}}", "\"a\"", "1", "true", "null", "[1]", "[null]", "[\"a\"]",
                "[[]]", "[{},[{}]]", "[{},false]")) {
            pages.add("{\"files\":" + files + "}");
        }
        pages.add("{\"files\":1,\"files\":[]}");
        pages.add("{\"files\":[],\"files\":{}}");
        return pages;
    }

    static InputStream stream(final String content) {
        return new ByteArrayInputStream(content.getBytes(UTF_8));
    }

    static byte[] fixture(final String name) {
        try (var fixture = Pages.class.getResourceAsStream(name)) {
            return Objects.requireNonNull(fixture, name).readAllBytes();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Pages() {
    }
}
