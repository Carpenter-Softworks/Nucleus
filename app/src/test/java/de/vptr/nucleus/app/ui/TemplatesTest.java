package de.vptr.nucleus.app.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * No template may switch off Qute's escaping, carry a script or a style, which the page's policy would block, or leave
 * an attribute value unquoted, where escaping does not keep a value inside it. Qute escapes by the name's ending, so
 * every template is a {@code .html}. This catches the usual ways, not every one. Java code that hands a template Qute's
 * {@code RawString} is left to {@code ArchitectureTest}, which catches its use; a template parsed from a string is
 * caught by neither.
 */
class TemplatesTest {

    /** A start tag, whose quoted values and Qute expressions may hold a {@code >}. */
    private static final Pattern TAG = Pattern.compile("<[a-zA-Z](?:\"[^\"]*+\"|'[^']*+'|\\{[^}]*+}|[^'\">{]++)*+>");
    private static final Pattern QUOTED = Pattern.compile("\"[^\"]*+\"|'[^']*+'");

    /** What is forbidden anywhere in a template. */
    private enum Anywhere {
        RAW("(?:\\.|\\[\\s*+[\"'])(?:raw|safe)\\b"), SCRIPT("<script"), STYLE_ELEMENT("<style"),
        STYLE_ATTRIBUTE("style\\s*+="), SCRIPT_URL("javascript:");

        private final Pattern pattern;

        Anywhere(final String pattern) {
            this.pattern = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
        }
    }

    /** What is forbidden in a tag, once its quoted values are taken out. */
    private enum InTag {
        EVENT_HANDLER("[\\s/\"'}]on[a-z]++\\s*+="), UNQUOTED_VALUE("=\\s*+[^\\s\"']"),
        BARE_EXPRESSION("[\\s\"'}]\\{[^#/!]");

        private final Pattern pattern;

        InTag(final String pattern) {
            this.pattern = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
        }
    }

    @Test
    void templatesKeepTheRules() throws IOException {
        final List<Path> templates;
        try (var files = Files.walk(Path.of("src/main/resources/templates"))) {
            templates = files.filter(Files::isRegularFile).toList();
        }
        assertFalse(templates.isEmpty());
        for (final var template : templates) {
            assertTrue(template.toString().endsWith(".html"), template.toString());
            assertEquals(List.of(), violations(Files.readString(template)), template.toString());
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`',
            value = { "RAW | <p>{page.since.raw}</p>", "RAW | <p>{page.since.safe}</p>",
                    "RAW | <p>{page.since['raw']}</p>", "SCRIPT | <SCRIPT src=\"/a.js\"></SCRIPT>",
                    "STYLE_ELEMENT | <style>p {}</style>", "STYLE_ATTRIBUTE | <p style=\"color: red\">a</p>",
                    "SCRIPT_URL | <a href=\"javascript:void(0)\">a</a>", "EVENT_HANDLER | <p onclick=\"go()\">a</p>",
                    "UNQUOTED_VALUE | <p class={page.since}>a</p>", "UNQUOTED_VALUE | <p title=\"a>b\" id = x>a</p>",
                    "EVENT_HANDLER | <p {#if page.running > 0}onclick=\"go()\"{/if}>a</p>",
                    "BARE_EXPRESSION | <td {row.attributes}>a</td>" })
    void catchesViolation(final String kind, final String template) {
        assertEquals(List.of(kind), violations(template));
    }

    /** The names of the rules that the template breaks. */
    private static List<String> violations(final String template) {
        final var tags =
                TAG.matcher(template).results().map(tag -> QUOTED.matcher(tag.group()).replaceAll("\"\"")).toList();
        final var anywhere = List.of(Anywhere.values()).stream().filter(rule -> rule.pattern.matcher(template).find())
                .map(Enum::name);
        final var inTag = List.of(InTag.values()).stream()
                .filter(rule -> tags.stream().anyMatch(tag -> rule.pattern.matcher(tag).find())).map(Enum::name);
        return Stream.concat(anywhere, inTag).toList();
    }
}
