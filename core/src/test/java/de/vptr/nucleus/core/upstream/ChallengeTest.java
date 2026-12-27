package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ChallengeTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '^', textBlock = """
            Bearer realm="https://a.example/token",service="s"   | https://a.example/token | s
            Basic realm="x", Bearer realm="r",service="s"        | r                       | s
            Bearer realm="r",service="s", Basic realm="x"        | r                       | s
            Negotiate abc==, Bearer realm="r"                    | r                       |
            Newauth a=1, b=2, Bearer realm=r                     | r                       |
            bearer REALM="r", Service = "s"                      | r                       | s
            Bearer realm="https://a.example/t,x",service="a \\"b\\", c\\\\" | https://a.example/t,x | a "b", c\\
            Bearer realm="https://gcr.example/v2/token",service=gcr.example | https://gcr.example/v2/token | gcr.example
            Bearer realm=r,service=s                             | r                       | s
            Bearer realm="r",error="insufficient_scope",foo=bar,scope="repository:a:push,pull" | r |
            Bearer realm="r", Bearer realm="q",service="s"       | r                       |
            Bearer service="s",service="t",realm="r"             | r                       | s
            """)
    void readsTheFirstBearerChallenge(final String field, final String realm, final String service) throws IOException {
        assertEquals(Optional.of(new Challenge(realm, Optional.ofNullable(service))), Challenge.of(field, "up.test"));
    }

    @Test
    void readsFieldOfTheLargestLength() throws IOException {
        final var realm = "r".repeat(4096 - "Bearer realm=".length());

        assertEquals(Optional.of(new Challenge(realm, Optional.empty())),
                Challenge.of("Bearer realm=" + realm, "up.test"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "Bearer realm=", "Basic realm=" })
    void refusesFieldLargerThanAllowed(final String start) {
        final var field = start + "r".repeat(4097 - start.length());

        final var failure = assertThrows(IOException.class, () -> Challenge.of(field, "up.test"));

        assertEquals(IOException.class, failure.getClass());
        assertEquals("up.test: a WWW-Authenticate field larger than allowed", failure.getMessage());
    }

    @Test
    void showsNeitherRealmNorService() {
        assertEquals("Challenge", new Challenge("https://a.example/path", Optional.of("service")).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "", ",", "Basic realm=\"x\"", "Basic realm=\"x, Bearer realm=y\"", "Basic realm=\"x\",,",
            "Bearerx realm=\"r\"" })
    void findsNoBearerChallenge(final String field) throws IOException {
        assertEquals(Optional.empty(), Challenge.of(field, "up.test"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "Bearer", "Bearer abc==", "Bearer service=\"s\"", "Bearer realm=\"a\",realm=\"b\"",
            "Bearer service=\"s\", realm", "Bearer realm=\"r\",,service=s", "Bearer , realm=\"r\"",
            "Basic, Bearer realm=\"r\"" })
    void refusesBearerChallengeThatCannotBeRead(final String field) {
        final var failure = assertThrows(IOException.class, () -> Challenge.of(field, "up.test"));

        assertEquals(IOException.class, failure.getClass());
        assertEquals("up.test: a Bearer challenge that cannot be read", failure.getMessage());
    }
}
