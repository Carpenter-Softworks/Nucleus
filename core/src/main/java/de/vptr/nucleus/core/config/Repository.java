package de.vptr.nucleus.core.config;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * One cached repository. {@code publicUrl} is in the form {@code ConfigLoader} stores (lower-case host, no default
 * port, path ending in a slash), which matching the Host header relies on. Links to the repository are built from it.
 * For OCI, its path is an image-name prefix that clients send after {@code /v2/}, so a link is not simply resolved
 * against it, and {@link #requestPath} differs from it. {@code access} is who may read it: {@link #ANONYMOUS} alone, or
 * names of tokens. {@code upstreams} are mirrors of the same content, in the order they are asked. {@code quota}, if
 * there is one, is the most in bytes that the repository may take of the store. {@code freshness} says how long its
 * content that can change is served without asking them again. {@code deniedPaths} are not served, nor is anything
 * below them; they neither start nor end in a slash. {@code artifactBaseUrl}, for a PyPI repository alone, is where the
 * index has its files.
 */
public record Repository(String name, Format format, URI publicUrl, Set<String> access, List<Upstream> upstreams,
        Optional<Long> quota, Freshness freshness, Set<String> deniedPaths, Optional<URI> artifactBaseUrl) {

    /** The word in {@code access} for everyone, without a token. No token has this name. */
    public static final String ANONYMOUS = "anonymous";

    /** Copies the collections, so that nobody can change them later. */
    public Repository {
        access = Set.copyOf(access);
        upstreams = List.copyOf(upstreams);
        deniedPaths = Set.copyOf(deniedPaths);
    }

    /**
     * The path under which clients ask for the repository, which ends in a slash: the path of {@code publicUrl}, for
     * OCI with {@code /v2} in front of it.
     */
    public String requestPath() {
        final var path = this.publicUrl.getRawPath();
        return this.format == Format.OCI ? "/v2" + path : path;
    }

    public boolean isAnonymous() {
        return this.access.equals(Set.of(ANONYMOUS));
    }
}
