package de.vptr.nucleus.core.p2;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import de.vptr.nucleus.core.digest.Digest;
import de.vptr.nucleus.core.digest.DigestAlgorithm;
import de.vptr.nucleus.core.digest.UntrustedContentException;

/**
 * What an artifacts document says about one artifact: the checksums it names, not checked.
 *
 * <p>
 * Values are trimmed, and of two equal names of a property the later wins.
 *
 * @param checksums
 *            of the artifact, by the name of their property
 */
public record ListedArtifact(Map<String, String> checksums) {

    /** The checksums by name, the preferred first. All that the first group with any of them names count. */
    private static final List<Map<String, DigestAlgorithm>> PREFERENCE = List.of(
            Map.of("download.checksum.sha-256", DigestAlgorithm.SHA256, "download.checksum.sha-512",
                    DigestAlgorithm.SHA512),
            Map.of("download.checksum.sha-1", DigestAlgorithm.SHA1),
            Map.of("download.checksum.md5", DigestAlgorithm.MD5), Map.of("download.md5", DigestAlgorithm.MD5));

    /** The properties that are kept: a document can name any number of others. */
    private static final Set<String> KEPT =
            Stream.concat(PREFERENCE.stream().flatMap(group -> group.keySet().stream()), Stream.of("format"))
                    .collect(Collectors.toUnmodifiableSet());

    /** Copies the checksums. */
    public ListedArtifact {
        checksums = Map.copyOf(checksums);
    }

    /** Empty if the document does not list the artifact as a file to be served as it is. */
    static Optional<ListedArtifact> find(final XMLStreamReader document, final P2File.Artifact artifact)
            throws XMLStreamException {
        while (document.hasNext()) {
            if (document.next() == XMLStreamConstants.START_ELEMENT && "artifact".equals(document.getLocalName())
                    && names(document, "classifier", artifact.classifier()) && names(document, "id", artifact.id())
                    && names(document, "version", artifact.version())) {
                final var listed = read(document);
                if (listed.isPresent()) {
                    return listed;
                }
            }
        }
        return Optional.empty();
    }

    /** The digests that the content has to match; empty if the document names none. */
    @SuppressWarnings("PMD.PreserveStackTrace") // its text can quote the document
    Set<Digest> digests() throws UntrustedContentException {
        try {
            for (final var group : PREFERENCE) {
                final var digests = group.entrySet().stream()
                        .flatMap(named -> Optional.ofNullable(this.checksums.get(named.getKey()))
                                .map(hex -> new Digest(named.getValue(), hex)).stream())
                        .collect(Collectors.toUnmodifiableSet());
                if (!digests.isEmpty()) {
                    return digests;
                }
            }
            return Set.of();
        } catch (final IllegalArgumentException e) {
            throw new UntrustedContentException("The artifacts document names an unreadable digest");
        }
    }

    /** Reads the artifact the reader is at to its end; empty if p2 would have to unpack its file. */
    private static Optional<ListedArtifact> read(final XMLStreamReader document) throws XMLStreamException {
        final var properties = new HashMap<String, String>();
        var packed = false;
        var child = "";
        // Of the elements open inside the artifact.
        var depth = 0;
        while (depth >= 0) {
            final var event = document.next();
            if (event == XMLStreamConstants.END_ELEMENT) {
                depth--;
            } else if (event == XMLStreamConstants.START_ELEMENT) {
                depth++;
                if (depth == 1) {
                    child = document.getLocalName();
                } else if (depth == 2) {
                    packed |= takeIn(document, child, properties);
                }
            }
        }
        return packed || "packed".equals(properties.remove("format")) ? Optional.empty()
                : Optional.of(new ListedArtifact(properties));
    }

    /** Takes in an element inside a child of the artifact; true for a step, which p2 has to unpack the file with. */
    private static boolean takeIn(final XMLStreamReader document, final String child,
            final Map<String, String> properties) {
        final var element = document.getLocalName();
        if ("properties".equals(child) && "property".equals(element)) {
            final var value = attribute(document, "value");
            attribute(document, "name").filter(KEPT::contains)
                    .ifPresent(name -> value.ifPresent(v -> properties.put(name, v)));
        }
        return "processing".equals(child) && "step".equals(element);
    }

    private static boolean names(final XMLStreamReader document, final String attribute, final String expected) {
        return attribute(document, attribute).filter(expected::equals).isPresent();
    }

    /** The trimmed value of the attribute. The reader's own look-up would let {@code x:id} answer for {@code id}. */
    private static Optional<String> attribute(final XMLStreamReader document, final String name) {
        for (var i = 0; i < document.getAttributeCount(); i++) {
            if (name.equals(document.getAttributeLocalName(i)) && document.getAttributePrefix(i).isEmpty()) {
                return Optional.of(document.getAttributeValue(i).strip());
            }
        }
        return Optional.empty();
    }
}
