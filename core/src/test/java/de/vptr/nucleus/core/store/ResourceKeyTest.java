package de.vptr.nucleus.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ResourceKeyTest {

    /** 1998 bytes of UTF-8 in 999 characters. */
    private static final String LONG_PATH = "é".repeat(999);

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "a\nb", "a\0b", "a\u007fb", "a\u0085b", "a\uD800" })
    void everyPartIsChecked(final String part) {
        assertThrows(IllegalArgumentException.class, () -> new ResourceKey(part, "u", "p"));
        assertThrows(IllegalArgumentException.class, () -> new ResourceKey("r", part, "p"));
        assertThrows(IllegalArgumentException.class, () -> new ResourceKey("r", "u", part));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/", "/a", "a//b", "a//", ".", "..", "./a", "a/.", "a/./b", "a/..", "a/../b" })
    void pathHasNoLeadingSlashAndNoEmptyOrDotSegment(final String path) {
        assertThrows(IllegalArgumentException.class, () -> new ResourceKey("r", "u", path));
    }

    @ParameterizedTest
    @ValueSource(strings = { "a/", "a/b/", ".a/b.", "a/...", "a/..b", "a/.../c" })
    void trailingSlashAndDotsWithinSegmentAreLegal(final String path) {
        assertEquals(path, new ResourceKey("r", "https://u//..", path).path());
    }

    @Test
    void lengthIsLimitedInBytesOverAllParts() {
        assertEquals(LONG_PATH, new ResourceKey("r", "u", LONG_PATH).path());
        assertThrows(IllegalArgumentException.class, () -> new ResourceKey("rr", "u", LONG_PATH));
    }
}
