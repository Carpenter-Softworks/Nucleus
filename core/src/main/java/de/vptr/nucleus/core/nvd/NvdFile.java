package de.vptr.nucleus.core.nvd;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A data feed of NVD or the {@code .meta} beside it.
 *
 * <p>
 * The path is {@code nvdcve-2.0-<feed>.json.gz} or {@code nvdcve-2.0-<feed>.meta}, the feed being {@code modified} or a
 * year from 2000 to 2099. Any other path throws {@link IllegalArgumentException}.
 *
 * @param path
 *            below the repository, without a leading slash: it is sent upstream as it is
 */
public record NvdFile(String path) {

    // DeniedPathForms has a copy.
    private static final Pattern SERVED = Pattern.compile("nvdcve-2\\.0-(modified|20\\d\\d)\\.(meta|json\\.gz)");
    private static final String META = ".meta";
    private static final String FEED = ".json.gz";

    /** Refuses a path that is no feed and no {@code .meta}. */
    public NvdFile {
        if (!SERVED.matcher(path).matches()) {
            throw new IllegalArgumentException("Not a data feed of NVD or its .meta");
        }
    }

    /**
     * Empty for a path that is no feed and no {@code .meta}.
     *
     * @param path
     *            as for {@link #path()}
     */
    public static Optional<NvdFile> of(final String path) {
        return SERVED.matcher(path).matches() ? Optional.of(new NvdFile(path)) : Optional.empty();
    }

    /** Whether this is a {@code .meta}, not a feed. */
    public boolean isMeta() {
        return this.path.endsWith(META);
    }

    /** The feed beside this {@code .meta}; a feed gives itself. */
    public NvdFile feed() {
        return this.isMeta() ? new NvdFile(this.path.substring(0, this.path.length() - META.length()) + FEED) : this;
    }

    /** The {@code .meta} beside this feed; a {@code .meta} gives itself. */
    public NvdFile meta() {
        return this.isMeta() ? this : new NvdFile(this.path.substring(0, this.path.length() - FEED.length()) + META);
    }
}
