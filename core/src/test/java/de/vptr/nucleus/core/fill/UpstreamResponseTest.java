package de.vptr.nucleus.core.fill;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import org.junit.jupiter.api.Test;

class UpstreamResponseTest {

    private static Optional<String> kept(final String contentType) {
        return new UpstreamResponse(InputStream.nullInputStream(), OptionalLong.empty(), Optional.of(contentType),
                Set.of()).contentType();
    }

    @Test
    void laterMirrorIsNamedOnlyWhenGiven() {
        assertEquals(Optional.empty(),
                new UpstreamResponse(InputStream.nullInputStream(), OptionalLong.empty(), Optional.empty(), Set.of())
                        .laterMirror());
        assertEquals(Optional.of("mirror.example"), new UpstreamResponse(InputStream.nullInputStream(),
                OptionalLong.empty(), Optional.empty(), Set.of(), Optional.of("mirror.example")).laterMirror());
    }

    @Test
    void unusableContentTypeIsDropped() {
        for (final var unusable : List.of("", "   ", " text/plain", "a".repeat(256), "text/plain\r\nSet-Cookie: a=b",
                "text/plain\n", "text/\tplain", "text/pläin", "text/plain" + (char) 0x7F)) {
            assertEquals(Optional.empty(), kept(unusable), unusable);
        }
        for (final var usable : List.of("a".repeat(255), "text/plain; charset=utf-8", "application/java-archive")) {
            assertEquals(Optional.of(usable), kept(usable));
        }
    }
}
