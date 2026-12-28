package de.vptr.nucleus.e2e;

/**
 * A package of random content above the 64 KiB up to which nucleus verifies before it answers, made by
 * {@link AptClient#build}.
 */
final class AptPackage {

    static final String VERSION = "1.0";

    private final String name;
    private final byte[] file;
    private final String contentSha256;
    private final String control;

    /**
     * Takes the package's name, the {@code .deb}, the SHA-256 of the file that it installs, in hex, and the fields of
     * its control file, each line ended.
     */
    AptPackage(final String name, final byte[] file, final String contentSha256, final String control) {
        this.name = name;
        this.file = file.clone();
        this.contentSha256 = contentSha256;
        this.control = control;
    }

    String name() {
        return this.name;
    }

    /** Returns the {@code .deb}. */
    byte[] file() {
        return this.file.clone();
    }

    /** Returns the SHA-256 of the file that the package installs, in hex. */
    String contentSha256() {
        return this.contentSha256;
    }

    /** Returns the name of the {@code .deb}. */
    String fileName() {
        return this.name + "_" + VERSION + "_all.deb";
    }

    /** Returns the path of the {@code .deb} in a repository. */
    String path() {
        return "pool/" + this.name + "/" + this.fileName();
    }

    /** Returns the path under which nucleus caches the {@code .deb} once it is checked. */
    String cachedPath() {
        return this.name + "/" + VERSION + "/-/" + this.path();
    }

    /** Returns where the random content is on a system that has the package installed, without the leading slash. */
    String installedFile() {
        return "usr/share/" + this.name + "/content.bin";
    }

    /** Returns what a {@code Packages} index says of the package. */
    String stanza() {
        return "%sFilename: %s\nSize: %d\nSHA256: %s\n\n".formatted(this.control, this.path(), this.file.length,
                this.sha256());
    }

    /** Returns the SHA-256 of the {@code .deb}, in hex. */
    String sha256() {
        return Library.checksum("SHA-256", this.file);
    }
}
