package de.vptr.nucleus.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** CodeQL says nothing of a row in its models whose class or method does not exist, and then misses what it named. */
class CodeqlModelsTest {

    private static final Path MODELS = Path.of("../.github/codeql/extensions/nucleus-java/models/untrusted.yml");
    private static final Pattern ROW =
            Pattern.compile("- \\[\"([^\"]+)\", \"([^\"]+)\", (?:true|false), \"([^\"]+)\",.*");

    @ParameterizedTest
    @MethodSource("rows")
    void namesMethodThatExists(final String type, final String method) throws ClassNotFoundException {
        assertTrue(
                Arrays.stream(Class.forName(type).getDeclaredMethods()).map(Method::getName).anyMatch(method::equals),
                type + "." + method);
    }

    private static Stream<Arguments> rows() throws IOException {
        return Files.readAllLines(MODELS).stream().map(String::strip).filter(line -> line.startsWith("- ["))
                .map(line -> {
                    final var row = ROW.matcher(line);
                    assertTrue(row.matches(), line);
                    return Arguments.of(row.group(1) + "." + row.group(2), row.group(3));
                });
    }
}
