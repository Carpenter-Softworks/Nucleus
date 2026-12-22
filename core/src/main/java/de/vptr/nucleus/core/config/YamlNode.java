package de.vptr.nucleus.core.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Compose;
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException;
import org.snakeyaml.engine.v2.exceptions.ReaderException;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.snakeyaml.engine.v2.nodes.CollectionNode;
import org.snakeyaml.engine.v2.nodes.MappingNode;
import org.snakeyaml.engine.v2.nodes.Node;
import org.snakeyaml.engine.v2.nodes.ScalarNode;
import org.snakeyaml.engine.v2.nodes.SequenceNode;

/**
 * A value in the configuration file with the key path and the line it stands at, which every error names. An error
 * never quotes the value.
 */
record YamlNode(Path file, String path, int line, Node node) {

    private static final String ROOT = "configuration";
    private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]*");

    /** Lets a key that is not a scalar through, so that it is reported with its line like any other bad key. */
    private static final LoadSettings SETTINGS = LoadSettings.builder().setAllowNonScalarKeys(true).build();

    static YamlNode read(final Path file) {
        try {
            return parse(file, Files.readString(file));
        } catch (final IOException e) {
            throw new ConfigException(file + ": cannot be read", e);
        }
    }

    // The cause quotes the text around the problem.
    @SuppressWarnings("PMD.PreserveStackTrace")
    private static YamlNode parse(final Path file, final String text) {
        try {
            return new Compose(SETTINGS).composeString(text).map(node -> new YamlNode(file, ROOT, lineOf(node), node))
                    .orElseThrow(() -> new ConfigException(file + ": is empty"));
        } catch (final YamlEngineException e) {
            throw new ConfigException(file + lineOf(e, text) + ": not well-formed YAML");
        }
    }

    /** The children by name, in file order. */
    Map<String, YamlNode> mapping() {
        return this.mapping("must be a mapping");
    }

    /** As {@link #mapping()}, with the problem to report when this is something else. */
    Map<String, YamlNode> mapping(final String mismatch) {
        final var children = new LinkedHashMap<String, YamlNode>();
        for (final var tuple : this.require(MappingNode.class, mismatch).getValue()) {
            final var key = tuple.getKeyNode();
            if (!(key instanceof final ScalarNode scalar) || key.getAnchor().isPresent()
                    || !PLAIN_NAME.matcher(scalar.getValue()).matches()) {
                throw new YamlNode(this.file, this.path, lineOf(key), key).error("has a key that is not a plain name");
            }
            final var name = scalar.getValue();
            final var child = new YamlNode(this.file, ROOT.equals(this.path) ? name : this.path + "." + name,
                    lineOf(key), tuple.getValueNode());
            if (children.putIfAbsent(name, child) != null) {
                throw child.error("duplicate key");
            }
        }
        return children;
    }

    /** Checks that this is a mapping with no other keys than these. */
    YamlNode only(final String... keys) {
        final var known = List.of(keys);
        this.mapping().forEach((name, child) -> {
            if (!known.contains(name)) {
                throw child.error("unknown key; expected one of: " + String.join(", ", known));
            }
        });
        return this;
    }

    Optional<YamlNode> find(final String key) {
        return Optional.ofNullable(this.mapping().get(key));
    }

    YamlNode get(final String key) {
        return this.find(key).orElseThrow(() -> this.error("missing key \"" + key + "\""));
    }

    List<YamlNode> list() {
        final var items = this.require(SequenceNode.class, "must be a list").getValue();
        return IntStream.range(0, items.size()).mapToObj(index -> new YamlNode(this.file, this.path + "[" + index + "]",
                lineOf(items.get(index)), items.get(index))).toList();
    }

    /** The scalar as it is written, whatever its YAML type. */
    String text() {
        return this.require(ScalarNode.class, "must be a single value").getValue();
    }

    ConfigException error(final String problem) {
        return new ConfigException(this.file + ":" + this.line + ": " + this.path + ": " + problem);
    }

    /** Refuses anchors, and with them every alias, since the parser hands out the anchored node for an alias. */
    private <T extends Node> T require(final Class<T> kind, final String mismatch) {
        if (this.node.getAnchor().isPresent()) {
            throw this.error("must not use an anchor or an alias");
        }
        if (this.isEmpty()) {
            throw this.error("must not be empty");
        }
        if (!kind.isInstance(this.node)) {
            throw this.error(mismatch);
        }
        return kind.cast(this.node);
    }

    private boolean isEmpty() {
        return this.node instanceof final ScalarNode scalar ? scalar.getValue().isEmpty()
                : ((CollectionNode<?>) this.node).getValue().isEmpty();
    }

    private static int lineOf(final Node node) {
        return node.getStartMark().orElseThrow().getLine() + 1;
    }

    /** The line with its colon, or nothing for the few errors the parser gives no position for. */
    private static String lineOf(final YamlEngineException problem, final String text) {
        return switch (problem) {
            case final MarkedYamlEngineException marked ->
                marked.getProblemMark().map(mark -> ":" + (mark.getLine() + 1)).orElse("");
            case final ReaderException reader ->
                ":" + (text.codePoints().limit(reader.getPosition()).filter(point -> point == '\n').count() + 1);
            default -> "";
        };
    }
}
