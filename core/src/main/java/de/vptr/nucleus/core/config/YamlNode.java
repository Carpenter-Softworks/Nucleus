package de.vptr.nucleus.core.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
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
import org.snakeyaml.engine.v2.nodes.Tag;

/**
 * A value in the configuration file with the key path and the line it stands at, which every error raised by
 * {@link #error} and {@link #warn} name. Neither quotes a value or an unknown key, because a misplaced secret can be
 * either.
 *
 * @param warnings
 *            takes what {@link #warn} reports, for this value and for those below it
 */
record YamlNode(Path file, String path, int line, Node node, Consumer<String> warnings) {

    private static final String ROOT = "configuration";
    private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]*");

    private static final Set<Tag> TAGS = Set.of(Tag.MAP, Tag.SEQ, Tag.STR, Tag.INT, Tag.FLOAT, Tag.BOOL);

    /** The other spellings of null, which the parser's default schema reads as text. */
    private static final Pattern NULL = Pattern.compile("~|Null|NULL");

    /** Lets a key that is not a scalar through, so that it is reported with its line like any other bad key. */
    private static final LoadSettings SETTINGS = LoadSettings.builder().setAllowNonScalarKeys(true).build();

    static YamlNode read(final Path file, final Consumer<String> warnings) {
        try {
            return parse(file, Files.readString(file), warnings);
        } catch (final IOException e) {
            throw new ConfigException(file + ": cannot be read", e);
        }
    }

    // The cause quotes the text around the problem.
    @SuppressWarnings("PMD.PreserveStackTrace")
    private static YamlNode parse(final Path file, final String text, final Consumer<String> warnings) {
        try {
            return new Compose(SETTINGS).composeString(text)
                    .map(node -> new YamlNode(file, ROOT, lineOf(node), node, warnings))
                    .orElseThrow(() -> new ConfigException(file + ": is empty"));
        } catch (final YamlEngineException | NumberFormatException e) { // the latter for an invalid \U escape
            throw new ConfigException(file + lineOf(e, text) + ": cannot be parsed as YAML");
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
                throw this.errorAt(lineOf(key), "has a key that is not a plain name: letters, digits and hyphens,"
                        + " starting with a letter or digit");
            }
            final var name = scalar.getValue();
            final var child = new YamlNode(this.file, ROOT.equals(this.path) ? name : this.path + "." + name,
                    lineOf(key), tuple.getValueNode(), this.warnings);
            if (children.putIfAbsent(name, child) != null) {
                throw this.errorAt(child.line, "duplicate key");
            }
        }
        return children;
    }

    /** Checks that this is a mapping with no other keys than these. */
    YamlNode only(final String... keys) {
        final var known = List.of(keys);
        this.mapping().forEach((name, child) -> {
            if (!known.contains(name)) {
                throw this.errorAt(child.line, "unknown key; expected one of: " + String.join(", ", known));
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
                lineOf(items.get(index)), items.get(index), this.warnings)).toList();
    }

    /** The scalar as it is written, also a number or a boolean. */
    String text() {
        return this.require(ScalarNode.class, "must be a single value").getValue();
    }

    boolean trueOrFalse() {
        return switch (this.text()) {
            case "true" -> true;
            case "false" -> false;
            default -> throw this.error("must be true or false");
        };
    }

    ConfigException error(final String problem) {
        return this.errorAt(this.line, problem);
    }

    /** Reports a problem that does not stop the start. */
    void warn(final String problem) {
        this.warnings.accept(this.message(this.line, problem));
    }

    /** An error at this path but another line, such as that of a key which the path must not name. */
    private ConfigException errorAt(final int at, final String problem) {
        return new ConfigException(this.message(at, problem));
    }

    private String message(final int at, final String problem) {
        return this.file + ":" + at + ": " + this.path + ": " + problem;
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
        if (this.isNullOrTagged()) {
            throw this.error("must not be null, carry a tag or use ${…}");
        }
        return kind.cast(this.node);
    }

    private boolean isEmpty() {
        return this.node instanceof final ScalarNode scalar ? scalar.getValue().isEmpty()
                : ((CollectionNode<?>) this.node).getValue().isEmpty();
    }

    private boolean isNullOrTagged() {
        return !TAGS.contains(this.node.getTag()) || (this.node instanceof final ScalarNode scalar && scalar.isPlain()
                && NULL.matcher(scalar.getValue()).matches());
    }

    private static int lineOf(final Node node) {
        return node.getStartMark().orElseThrow().getLine() + 1;
    }

    /** The line with its colon, or nothing for the few errors the parser gives no position for. */
    private static String lineOf(final RuntimeException problem, final String text) {
        return switch (problem) {
            case final MarkedYamlEngineException marked ->
                marked.getProblemMark().map(mark -> ":" + (mark.getLine() + 1)).orElse("");
            case final ReaderException reader ->
                ":" + (text.codePoints().limit(reader.getPosition()).filter(point -> point == '\n').count() + 1);
            default -> "";
        };
    }
}
