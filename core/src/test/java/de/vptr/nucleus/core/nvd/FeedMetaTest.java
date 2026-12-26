package de.vptr.nucleus.core.nvd;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

class FeedMetaTest {

    private static final String HASH = "B0B2000F64592C76DBDA04F555683DC217AEFEA24EDEFABEC52E09357DB9E52A";
    private static final String DATE_LINE = "lastModifiedDate:2026-12-25T18:00:09-05:00";
    private static final String SIZE_LINE = "gzSize:4639121";
    private static final String HASH_LINE = "sha256:" + HASH;
    /** As NVD sends it. */
    private static final String REAL =
            DATE_LINE + "\r\nsize:59372967\r\nzipSize:4639265\r\n" + SIZE_LINE + "\r\n" + HASH_LINE + "\r\n";
    private static final String THREE = DATE_LINE + "\n" + SIZE_LINE + "\n" + HASH_LINE;

    static Stream<String> accepted() {
        return Stream.of(REAL, REAL.replace("\r\n", "\n"), THREE, "\n\r\n" + THREE.replace("\n", "\r\n\r\n") + "\n\n",
                THREE.replace(HASH, "b0b2000f64592c76dbda04f555683dc217aefea24edefabec52e09357db9e52a"),
                THREE + "\nother:1", THREE + "\nother:1\nother:2\n:\nempty:",
                THREE.replace("2026-12-25T18:00:09-05:00", "2026-12-25T23:00:09Z"));
    }

    @ParameterizedTest
    @MethodSource("accepted")
    void readsDateSizeAndHash(final String content) {
        assertEquals(Optional.of(new FeedMeta(Instant.parse("2026-12-25T23:00:09Z"), 4_639_121,
                new Digest(DigestAlgorithm.SHA256, HASH))), parse(content));
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "999999999999999999" })
    void readsSizeOfOneToEighteenDigits(final String size) {
        assertEquals(Long.parseLong(size), parse(THREE.replace("4639121", size)).orElseThrow().gzSize());
    }

    static Stream<String> refused() {
        return Stream.of("", "\r\n\n", "text", THREE + "\nno colon",
                // Each key missing, and twice.
                SIZE_LINE + "\n" + HASH_LINE, DATE_LINE + "\n" + HASH_LINE, DATE_LINE + "\n" + SIZE_LINE,
                THREE + "\n" + DATE_LINE, THREE + "\n" + SIZE_LINE, THREE + "\n" + HASH_LINE,
                // A CR alone ends no line.
                THREE.replace("\n", "\r"), THREE + "\r");
    }

    @ParameterizedTest
    @MethodSource("refused")
    void refusesAnythingElse(final String content) {
        assertEquals(Optional.empty(), parse(content));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "2026-12-25T18:00:09", "2026-12-25", "2026-13-25T18:00:09Z", " 2026-12-25T18:00:09Z",
            "yesterday" })
    void refusesMalformedDate(final String date) {
        assertEquals(Optional.empty(), parse(THREE.replace("2026-12-25T18:00:09-05:00", date)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "-1", "+1", " 1", "1 ", "1.5", "0x1", "many", "1000000000000000000" })
    void refusesMalformedSize(final String size) {
        assertEquals(Optional.empty(), parse(THREE.replace("4639121", size)));
    }

    static Stream<String> malformedHashes() {
        return Stream.of("", HASH.substring(1), HASH + "A", "G" + HASH.substring(1), " " + HASH);
    }

    @ParameterizedTest
    @MethodSource("malformedHashes")
    void refusesMalformedHash(final String hash) {
        assertEquals(Optional.empty(), parse(THREE.replace(HASH, hash)));
    }

    private static Optional<FeedMeta> parse(final String content) {
        return FeedMeta.parse(content.getBytes(ISO_8859_1));
    }
}
