package de.vptr.nucleus.core.apt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.RefusedContentException;

/**
 * Reads the {@code InRelease} of a suite: a clearsigned list of the suite's indexes. Only the signed part counts. The
 * signature itself is not checked: apt does that, and nucleus has no keys. So what is read here is only as good as the
 * upstream. A document is held in memory whole, so whoever stores one limits its size.
 */
public final class SuiteRelease {

    private static final String MESSAGE = "-----BEGIN PGP SIGNED MESSAGE-----";
    private static final String SIGNATURE = "-----BEGIN PGP SIGNATURE-----";
    private static final String END = "-----END PGP SIGNATURE-----";
    private static final String FIELD = "SHA256:";
    /** A line of the section: digest, size and name. A size of 18 digits fits a long. */
    private static final Pattern ENTRY =
            Pattern.compile("[ \\t]++([0-9A-Fa-f]{64})[ \\t]++([0-9]{1,18}+)[ \\t]++([^ \\t]++)");

    private static final Pattern LINE_FEED = Pattern.compile("\n");

    private SuiteRelease() {
    }

    /**
     * Refuses a document that is not clearsigned, such as a web page or a cut-off file, or whose signed part has no
     * field {@code SHA256}.
     *
     * @throws RefusedContentException
     *             which quotes nothing of the document
     */
    public static void check(final byte[] document) throws IOException {
        final var lines = lines(document);
        final var last = lines.reversed().stream().filter(line -> !line.isEmpty()).findFirst();
        if (signed(lines).stream().noneMatch(SuiteRelease::isField)
                || lines.indexOf(SIGNATURE) != lines.lastIndexOf(SIGNATURE) || !last.equals(Optional.of(END))) {
            throw new RefusedContentException("Not a clearsigned InRelease with SHA256 checksums");
        }
    }

    /**
     * What the field {@code SHA256} gives for exactly this name, the first of several, empty if it does not list it.
     *
     * @param document
     *            is read to its end and left open
     */
    public static Optional<Listed> find(final InputStream document, final String name) throws IOException {
        var listing = false;
        for (final var line : signed(lines(document.readAllBytes()))) {
            if (!line.startsWith(" ") && !line.startsWith("\t")) {
                listing = isField(line);
            } else if (listing) {
                final var entry = ENTRY.matcher(line);
                if (entry.matches() && name.equals(entry.group(3))) {
                    return Optional.of(new Listed(new Digest(DigestAlgorithm.SHA256, entry.group(1)),
                            Long.parseLong(entry.group(2))));
                }
            }
        }
        return Optional.empty();
    }

    /** Split at line feeds only, as apt does, and without the white space at the end of a line. */
    private static List<String> lines(final byte[] document) {
        return LINE_FEED.splitAsStream(new String(document, StandardCharsets.UTF_8)).map(String::stripTrailing)
                .toList();
    }

    /**
     * What stands between the empty line that ends the header of the message and the signature, empty if the document
     * is not such a message.
     */
    private static List<String> signed(final List<String> lines) {
        final var start = lines.indexOf("") + 1;
        final var end = lines.indexOf(SIGNATURE);
        return lines.indexOf(MESSAGE) == 0 && start > 0 && end >= start ? lines.subList(start, end) : List.of();
    }

    private static boolean isField(final String line) {
        return line.regionMatches(true, 0, FIELD, 0, FIELD.length());
    }

    /** What an {@code InRelease} says of a file. */
    public record Listed(Digest sha256, long size) {
    }
}
