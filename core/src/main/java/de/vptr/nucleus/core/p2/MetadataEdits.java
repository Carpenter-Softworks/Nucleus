package de.vptr.nucleus.core.p2;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import de.vptr.nucleus.core.parse.RewrittenXml;

/** The edits to one p2 document that keep its readers at nucleus. One instance for each document. */
final class MetadataEdits implements RewrittenXml.Edits {

    private static final Set<String> REFERENCE = Set.of("uri", "url");
    /** The properties that send a client to another server. */
    private static final Set<String> PROPERTIES =
            Set.of("p2.mirrorsURL", "p2.mirrorsBaseURL", "p2.statsURI", "artifact.reference");
    private static final String OWN_OUTPUT = "${repoUrl}/";
    /** A document can name any number of hosts, and each would be a line in the log and an entry here. */
    private static final int MAX_REPORTED = 20;

    private final Locations locations;
    private final String directory;
    private final Consumer<String> leftOut;
    private final Set<String> reported = new HashSet<>();

    /**
     * Edits the document in this directory of the repository whose locations are given.
     *
     * @param leftOut
     *            gets a text for the log on what was left out, which quotes nothing of the document but a host
     */
    MetadataEdits(final Locations locations, final String directory, final Consumer<String> leftOut) {
        this.locations = locations;
        this.directory = directory;
        this.leftOut = leftOut;
    }

    /** Goes by the name alone, at any depth, since p2's own parser loses its place in some documents. */
    @Override
    public Optional<Map<String, String>> edit(final String name, final int depth, final Map<String, String> attributes)
            throws IOException {
        requireNoPrefix(name, attributes);
        if (depth == 1 && !"repository".equals(name)) {
            throw new IOException("The document is not a p2 repository");
        }
        return switch (name) {
            case "child" -> Optional.of(this.child(attributes));
            case "repository" -> depth == 1 ? Optional.of(attributes) : this.reference(attributes);
            case "property" ->
                Optional.of(attributes).filter(all -> !PROPERTIES.contains(all.getOrDefault("name", "").strip()));
            case "rule" -> this.rule(attributes);
            default -> Optional.of(attributes);
        };
    }

    /** p2 matches a name by the part behind the colon, which would get it past the rules. */
    private static void requireNoPrefix(final String name, final Map<String, String> attributes) throws IOException {
        if (name.indexOf(':') >= 0 || attributes.keySet().stream().anyMatch(key -> key.indexOf(':') >= 0)) {
            throw new IOException("A name with a prefix, which is not read");
        }
    }

    private Map<String, String> child(final Map<String, String> attributes) {
        if (!attributes.containsKey("location")) {
            return attributes;
        }
        final var edited = new LinkedHashMap<>(attributes);
        edited.computeIfPresent("location", (_, location) -> this.locations.of(this.directory, location)
                .orElseGet(() -> this.locations.outside(this.directory, location)));
        return edited;
    }

    private Optional<Map<String, String>> reference(final Map<String, String> attributes) {
        if (Collections.disjoint(attributes.keySet(), REFERENCE)) {
            return Optional.of(attributes);
        }
        final var edited = new LinkedHashMap<>(attributes);
        for (final var attribute : edited.entrySet()) {
            if (REFERENCE.contains(attribute.getKey())) {
                final var address = this.locations.of(this.directory, attribute.getValue());
                if (address.isEmpty()) {
                    this.report("a reference", this.locations.host(this.directory, attribute.getValue()));
                    return Optional.empty();
                }
                attribute.setValue(address.get());
            }
        }
        return Optional.of(edited);
    }

    private Optional<Map<String, String>> rule(final Map<String, String> attributes) {
        final var output = attributes.getOrDefault("output", "").strip();
        if (output.regionMatches(true, 0, OWN_OUTPUT, 0, OWN_OUTPUT.length())) {
            return Optional.of(attributes);
        }
        // An output can hold variables, which no URI may: the host is read from what stands before the first.
        final var variable = output.indexOf('$');
        final var fixed = variable < 0 ? output : output.substring(0, output.lastIndexOf('/', variable) + 1);
        // Nothing would resolve to the upstream's own host, which the rule does not name.
        this.report("a mapping rule", fixed.isEmpty() ? Optional.empty() : this.locations.host(this.directory, fixed));
        return Optional.empty();
    }

    /** Each text once, and after the last one that is listed, a single note that there are more. */
    private void report(final String what, final Optional<String> host) {
        final var text = what + host.map(" to "::concat).orElse(" that names no host");
        if (this.reported.size() <= MAX_REPORTED && this.reported.add(text)) {
            this.leftOut.accept(this.reported.size() <= MAX_REPORTED ? text : "more, which are not listed");
        }
    }
}
