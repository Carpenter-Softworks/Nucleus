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
    /**
     * The algorithms whose fields are read. Of those whose field a document has, only the first in this list counts.
     * {@code deniedDigests} holds SHA-256 alone, so only with it does such a rule refuse an index before its download.
     */
    private static final List<DigestAlgorithm> ALGORITHMS = List.of(DigestAlgorithm.SHA256, DigestAlgorithm.SHA512);

    private static final Pattern LINE_FEED = Pattern.compile("\n");

    private SuiteRelease() {
    }

    /**
     * Refuses a document that is not clearsigned, such as a web page or a cut-off file, or whose signed part has
     * neither a field {@code SHA256} nor {@code SHA512}.
     *
     * @throws RefusedContentException
     *             which quotes nothing of the document
     */
    public static void check(final byte[] document) throws IOException {
        final var lines = lines(document);
        final var last = lines.reversed().stream().filter(line -> !line.isEmpty()).findFirst();
        if (algorithm(signed(lines)).isEmpty() || lines.indexOf(SIGNATURE) != lines.lastIndexOf(SIGNATURE)
                || !last.equals(Optional.of(END))) {
            throw new RefusedContentException("Not a clearsigned InRelease with SHA256 or SHA512 checksums");
        }
    }

    /**
     * What the field {@code SHA256} gives for exactly this name, the first of several, empty if it does not list it.
     * {@code SHA512} counts only in a document without a field {@code SHA256}.
     *
     * @param document
     *            is read to its end and left open
     */
    public static Optional<Listed> find(final InputStream document, final String name) throws IOException {
        final var signed = signed(lines(document.readAllBytes()));
        return algorithm(signed).flatMap(algorithm -> find(signed, algorithm, name));
    }

    private static Optional<Listed> find(final List<String> signed, final DigestAlgorithm algorithm,
            final String name) {
        // A line of the section: digest, size and name. A size of 18 digits fits a long.
        final var pattern = Pattern.compile(
                "[ \\t]++([0-9A-Fa-f]{" + 2 * algorithm.length() + "})[ \\t]++([0-9]{1,18}+)[ \\t]++([^ \\t]++)");
        var listing = false;
        for (final var line : signed) {
            if (!line.startsWith(" ") && !line.startsWith("\t")) {
                listing = isField(line, algorithm);
            } else if (listing) {
                final var entry = pattern.matcher(line);
                if (entry.matches() && name.equals(entry.group(3))) {
                    return Optional
                            .of(new Listed(new Digest(algorithm, entry.group(1)), Long.parseLong(entry.group(2))));
                }
            }
        }
        return Optional.empty();
    }

    /** The algorithm whose field counts, empty if there is none. */
    private static Optional<DigestAlgorithm> algorithm(final List<String> signed) {
        return ALGORITHMS.stream().filter(algorithm -> signed.stream().anyMatch(line -> isField(line, algorithm)))
                .findFirst();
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

    private static boolean isField(final String line, final DigestAlgorithm algorithm) {
        final var field = algorithm.name() + ":";
        return line.regionMatches(true, 0, field, 0, field.length());
    }

    /** What an {@code InRelease} says of a file. */
    public record Listed(Digest digest, long size) {
    }
}
