package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.parse.JsonObjects.nextName;
import static de.vptr.nucleus.core.parse.JsonObjects.string;

import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.SequencedSet;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;

/**
 * What a project's page says of one file.
 *
 * @param filename
 *            a name in the grammar of {@link PypiFile}
 * @param url
 *            the upstream's link as it is on the page, neither resolved nor checked; empty if it is missing or no
 *            string
 * @param digests
 *            of the file, from the weakest algorithm to the strongest, one per algorithm
 * @param metadataDigests
 *            of the file's metadata, in the same order, from {@code core-metadata}, or from {@code dist-info-metadata}
 *            if that is missing; empty if the page offers none that can be checked
 * @param requiresPython
 *            {@code requires-python}, if it is a string
 * @param yanked
 *            empty if the file is not yanked, which an empty string says too, else the reason, which is empty for
 *            {@code true}
 * @param gpgSig
 *            {@code gpg-sig} as {@code true} or {@code false}, if it is a boolean
 * @param provenance
 *            {@code provenance}, if it is a string
 */
record FileEntry(String filename, Optional<String> url, SequencedSet<Digest> digests,
        SequencedSet<Digest> metadataDigests, Optional<String> requiresPython, Optional<String> yanked,
        Optional<String> gpgSig, Optional<String> provenance) {

    /**
     * The longest link that is resolved: resolving a relative one takes time that grows with the square of its length.
     */
    private static final int MAX_LINK = 8 * 1024;

    private static final SequencedSet<Digest> NO_DIGESTS = Collections.unmodifiableSequencedSet(new LinkedHashSet<>());

    /**
     * The upstream's link, resolved against this URL, without its fragment. Empty if it is missing, longer than
     * {@link #MAX_LINK} characters or no URL.
     *
     * @param base
     *            the URL of the page, or its directory, which gives another result only for a link that is a fragment
     *            alone, and for an empty one or a query alone if the page's URL has no path
     */
    Optional<URI> link(final URI base) {
        try {
            return this.url.filter(link -> link.length() <= MAX_LINK)
                    .map(link -> URI.create(base.resolve(URI.create(link)).toString().split("#", 2)[0]));
        } catch (final IllegalArgumentException _) { // its message quotes the link
            return Optional.empty();
        }
    }

    /**
     * Takes the members of one entry of {@code files} and applies the rules on what counts. Of two equal names the
     * later replaces the earlier entirely, also with another type.
     */
    static final class Builder {

        private Optional<String> filename = Optional.empty();
        private Optional<String> url = Optional.empty();
        private SequencedSet<Digest> hashes = NO_DIGESTS;
        private Optional<SequencedSet<Digest>> coreMetadata = Optional.empty();
        private Optional<SequencedSet<Digest>> distInfoMetadata = Optional.empty();
        private Optional<String> requiresPython = Optional.empty();
        private Optional<String> yanked = Optional.empty();
        private Optional<String> gpgSig = Optional.empty();
        private Optional<String> provenance = Optional.empty();

        /**
         * Takes a member, with the parser at its value. It reads {@code hashes}, {@code core-metadata} and
         * {@code dist-info-metadata} to their end if they are objects, and does not move the parser otherwise: the
         * caller skips what is left of the value.
         */
        void member(final String name, final JsonParser parser) throws IOException {
            switch (name) {
                case "filename" -> this.filename = string(parser).filter(PypiFile.Distribution::isFilename);
                case "url" -> this.url = string(parser);
                case "hashes" -> this.hashes = digests(parser);
                case "core-metadata" -> this.coreMetadata = Optional.of(digests(parser));
                case "dist-info-metadata" -> this.distInfoMetadata = Optional.of(digests(parser));
                default -> this.htmlMember(name, parser);
            }
        }

        /** Takes a member that only the HTML page shows; every other name is not read. */
        private void htmlMember(final String name, final JsonParser parser) throws IOException {
            switch (name) {
                case "requires-python" -> this.requiresPython = string(parser);
                case "yanked" -> this.yanked = parser.currentToken() == JsonToken.VALUE_TRUE ? Optional.of("")
                        : string(parser).filter(reason -> !reason.isEmpty());
                case "gpg-sig" ->
                    this.gpgSig = parser.currentToken().isBoolean() ? Optional.of(parser.getText()) : Optional.empty();
                case "provenance" -> this.provenance = string(parser);
                default -> {
                    // Nothing else is read.
                }
            }
        }

        /** Empty for an entry without a file name in the grammar, which is as if it were not on the page. */
        Optional<FileEntry> build() {
            return this.filename.map(name -> new FileEntry(name, this.url, this.hashes,
                    this.coreMetadata.or(() -> this.distInfoMetadata).orElse(NO_DIGESTS), this.requiresPython,
                    this.yanked, this.gpgSig, this.provenance));
        }
    }

    /**
     * The digests of an object of algorithm names and hex values, which the parser is at; none if it is at another
     * value. None either if any value of a known algorithm is no digest: the set is wrong, and no part of it is
     * trusted.
     */
    private static SequencedSet<Digest> digests(final JsonParser parser) throws IOException {
        // Empty for a known algorithm whose value is no digest.
        final var values = new EnumMap<DigestAlgorithm, Optional<Digest>>(DigestAlgorithm.class);
        if (parser.currentToken() == JsonToken.START_OBJECT) {
            for (var name = nextName(parser); name != null; name = nextName(parser)) {
                final var algorithm = DigestAlgorithm.named(name);
                if (algorithm.isPresent()) {
                    values.put(algorithm.get(), string(parser).flatMap(hex -> digest(algorithm.get(), hex)));
                }
                parser.skipChildren();
            }
        }
        final var digests = new LinkedHashSet<Digest>();
        if (values.values().stream().allMatch(Optional::isPresent)) {
            values.values().forEach(value -> digests.add(value.orElseThrow()));
        }
        return Collections.unmodifiableSequencedSet(digests);
    }

    private static Optional<Digest> digest(final DigestAlgorithm algorithm, final String hex) {
        try {
            return Optional.of(new Digest(algorithm, hex));
        } catch (final IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
