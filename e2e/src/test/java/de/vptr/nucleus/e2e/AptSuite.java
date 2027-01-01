package de.vptr.nucleus.e2e;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.GeneralSecurityException;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

/**
 * A suite that no other test has, with one component, {@code main}. {@link #publish} puts it on the upstream as an
 * archive holds it: a signed {@code InRelease} that lists the unpacked {@code Packages} and each file of the index,
 * those files by name and by hash, and the packages. The unpacked {@code Packages} itself is not there, as in Debian's
 * updates suites.
 */
final class AptSuite {

    /** A file of a suite's index. */
    enum Index {
        /** Alone, as Debian's updates suites have it. */
        XZ("Packages.xz"), GZIP("Packages.gz"),
        /** Only its start is that of bzip2: nucleus passes none of it on. */
        BZIP2("Packages.bz2"),
        /** The list of index patches, which apt asks for once it has an older {@code Packages}. */
        PATCHES("Packages.diff/Index");

        private final String file;

        Index(final String file) {
            this.file = file;
        }

        private byte[] of(final byte[] packages) {
            final var bytes = new ByteArrayOutputStream();
            try {
                switch (this) {
                    case XZ -> write(new XZOutputStream(bytes, new LZMA2Options()), packages);
                    case GZIP -> write(new GZIPOutputStream(bytes), packages);
                    case BZIP2 -> {
                        final var noise = new byte[200];
                        new Random().nextBytes(noise);
                        bytes.writeBytes("BZh9".getBytes(US_ASCII));
                        bytes.writeBytes(noise);
                    }
                    // PATCHES, the one kind left.
                    default -> bytes.writeBytes(
                            ("SHA256-Current: " + sha256(packages) + " " + packages.length + "\n").getBytes(US_ASCII));
                }
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            return bytes.toByteArray();
        }

        private static void write(final OutputStream out, final byte[] content) throws IOException {
            try (out) {
                out.write(content);
            }
        }
    }

    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'UTC'", Locale.ENGLISH);

    private final String name = "s" + UUID.randomUUID().toString().replace("-", "");
    private final String architecture;
    private final boolean byHash;
    private final List<Index> files;
    private final boolean copies;
    /** Of the hashes in the {@code InRelease}, as the JDK names it. */
    private final String algorithm;

    /**
     * A suite whose index has these files, for an architecture as {@code dpkg} names it.
     *
     * @param byHash
     *            whether the {@code InRelease} tells clients to ask for indexes by their hashes
     */
    AptSuite(final String architecture, final boolean byHash, final Index... files) {
        this(architecture, byHash, List.of(files), true, "SHA-256");
    }

    private AptSuite(final String architecture, final boolean byHash, final List<Index> files, final boolean copies,
            final String algorithm) {
        this.architecture = architecture;
        this.byHash = byHash;
        this.files = files;
        this.copies = copies;
        this.algorithm = algorithm;
    }

    /** Returns a suite like this one, of its own name, whose archive lacks the copies of its indexes by hash. */
    AptSuite withoutByHashCopies() {
        return new AptSuite(this.architecture, this.byHash, this.files, false, this.algorithm);
    }

    /** Returns a suite like this one, of its own name, whose {@code InRelease} gives SHA-512 alone. */
    AptSuite withSha512Alone() {
        return new AptSuite(this.architecture, this.byHash, this.files, this.copies, "SHA-512");
    }

    String name() {
        return this.name;
    }

    /** Returns the path of the {@code InRelease} in a repository. */
    String inRelease() {
        return "dists/" + this.name + "/InRelease";
    }

    /** Returns the directory of the index, as a path in a repository that ends in a slash. */
    String directory() {
        return "dists/" + this.name + "/" + this.listedDirectory();
    }

    /**
     * Puts the suite with these packages on the upstream, in place of what it had before. Returns the paths of its
     * index files in the order given, each as a client of the suite asks for it first: by its hash, or by its name.
     */
    List<String> publish(final Upstream upstream, final ClearSigned key, final AptPackage... packages)
            throws GeneralSecurityException {
        final var stanzas = new StringBuilder();
        for (final var one : packages) {
            upstream.publish(one.path(), one.file());
            stanzas.append(one.stanza());
        }
        final var unpacked = stanzas.toString().getBytes(US_ASCII);
        final var listed = new StringBuilder(this.line("Packages", unpacked));
        final var paths = new ArrayList<String>();
        for (final var index : this.files) {
            final var content = index.of(unpacked);
            listed.append(this.line(index.file, content));
            final var file = this.directory() + index.file;
            final var hashed = file.substring(0, file.lastIndexOf('/') + 1) + "by-hash/" + this.field() + "/"
                    + Library.checksum(this.algorithm, content);
            upstream.publish(file, content);
            if (this.copies) {
                upstream.publish(hashed, content);
            }
            paths.add(this.byHash ? hashed : file);
        }
        final var release = """
                Origin: nucleus e2e
                Suite: %1$s
                Codename: %1$s
                Date: %2$s
                %3$sArchitectures: %4$s
                Components: main
                %5$s:
                %6$s""".formatted(this.name, DATE.format(ZonedDateTime.now(ZoneOffset.UTC)),
                this.byHash ? "Acquire-By-Hash: yes\n" : "", this.architecture, this.field(), listed);
        upstream.publish(this.inRelease(), key.sign(release).getBytes(US_ASCII));
        return paths;
    }

    private String listedDirectory() {
        return "main/binary-" + this.architecture + "/";
    }

    /** The name of the field with the hashes, which is also that of their directory below {@code by-hash}. */
    private String field() {
        return this.algorithm.replace("-", "");
    }

    /** A line of the section with the hashes. */
    private String line(final String file, final byte[] content) {
        return " " + Library.checksum(this.algorithm, content) + " " + content.length + " " + this.listedDirectory()
                + file + "\n";
    }

    private static String sha256(final byte[] content) {
        return Library.checksum("SHA-256", content);
    }
}
