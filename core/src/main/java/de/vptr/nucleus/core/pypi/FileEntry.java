package de.vptr.nucleus.core.pypi;

import static de.vptr.nucleus.core.parse.JsonObjects.nextName;
import static de.vptr.nucleus.core.parse.JsonObjects.string;

import java.io.IOException;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Map;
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
 *            string. Never shown to a client
 * @param digests
 *            of the file, from the weakest algorithm to the strongest, one per algorithm
 * @param metadataDigests
 *            of the file's metadata, in the same order; empty if the page offers none that can be checked
 * @param requiresPython
 *            {@code requires-python}, if it is a string
 * @param yanked
 *            empty if the file is not yanked, else the reason, which is empty for {@code true}
 * @param gpgSig
 *            {@code gpg-sig} as {@code true} or {@code false}, if it is a boolean
 * @param provenance
 *            {@code provenance}, if it is a string
 */
record FileEntry(String filename, Optional<String> url, SequencedSet<Digest> digests,
        SequencedSet<Digest> metadataDigests, Optional<String> requiresPython, Optional<String> yanked,
        Optional<String> gpgSig, Optional<String> provenance) {

    /**
     * Takes the members of one entry of {@code files} and applies the rules on what counts. Of two equal names the
     * later replaces the earlier entirely, also with another type.
     */
    static final class Builder {

        private Optional<String> filename = Optional.empty();
        private Optional<String> url = Optional.empty();
        private Hashes hashes = new Hashes();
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
                case "hashes" -> {
                    this.newHashes();
                    this.hashes.read(parser);
                }
                case "core-metadata" -> this.coreMetadata = Optional.of(Hashes.of(parser));
                case "dist-info-metadata" -> this.distInfoMetadata = Optional.of(Hashes.of(parser));
                default -> this.htmlMember(name, parser);
            }
        }

        /** Takes a member that only the HTML page shows; every other name is not read. */
        private void htmlMember(final String name, final JsonParser parser) throws IOException {
            switch (name) {
                case "requires-python" -> this.requiresPython = string(parser);
                case "yanked" ->
                    this.yanked = parser.currentToken() == JsonToken.VALUE_TRUE ? Optional.of("") : string(parser);
                case "gpg-sig" ->
                    this.gpgSig = parser.currentToken().isBoolean() ? Optional.of(parser.getText()) : Optional.empty();
                case "provenance" -> this.provenance = string(parser);
                default -> {
                    // Nothing else is read.
                }
            }
        }

        /** Forgets the hashes of an earlier {@code hashes}, for a caller that passes each with {@link #hash}. */
        void newHashes() {
            this.hashes = new Hashes();
        }

        /** Takes one member of {@code hashes}, with the parser at its value, which it does not move. */
        void hash(final String algorithm, final JsonParser parser) throws IOException {
            this.hashes.put(algorithm, parser);
        }

        /** Empty for an entry without a file name in the grammar, which is as if it were not on the page. */
        Optional<FileEntry> build() {
            return this.filename.map(name -> new FileEntry(name, this.url, this.hashes.digests(),
                    this.coreMetadata.or(() -> this.distInfoMetadata).orElseGet(() -> new Hashes().digests()),
                    this.requiresPython, this.yanked, this.gpgSig, this.provenance));
        }
    }

    /** An object of algorithm names and hex values. */
    private static final class Hashes {

        /** Empty for a known algorithm whose value is no digest. */
        private final Map<DigestAlgorithm, Optional<Digest>> values = new EnumMap<>(DigestAlgorithm.class);

        /** Those of the value that the parser is at, which has none unless it is an object. */
        static SequencedSet<Digest> of(final JsonParser parser) throws IOException {
            final var hashes = new Hashes();
            hashes.read(parser);
            return hashes.digests();
        }

        void read(final JsonParser parser) throws IOException {
            if (parser.currentToken() == JsonToken.START_OBJECT) {
                for (var name = nextName(parser); name != null; name = nextName(parser)) {
                    this.put(name, parser);
                    parser.skipChildren();
                }
            }
        }

        void put(final String name, final JsonParser parser) throws IOException {
            final var algorithm = DigestAlgorithm.named(name);
            if (algorithm.isPresent()) {
                this.values.put(algorithm.get(), string(parser).flatMap(hex -> digest(algorithm.get(), hex)));
            }
        }

        /** Empty if any value of a known algorithm is no digest: the set is wrong, and no part of it is trusted. */
        SequencedSet<Digest> digests() {
            final var digests = new LinkedHashSet<Digest>();
            if (this.values.values().stream().allMatch(Optional::isPresent)) {
                this.values.values().forEach(value -> digests.add(value.orElseThrow()));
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
}
