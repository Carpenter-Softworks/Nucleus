package de.vptr.nucleus.core.config;

import java.net.URI;
import java.util.List;

/**
 * One cached repository. {@code publicUrl} is in the form {@code ConfigLoader} stores (lower-case host, no default
 * port, path ending in a slash), which matching the Host header relies on. Links to the repository are built from it,
 * except for OCI, where its path is an image-name prefix that clients send after {@code /v2/}. {@code upstreams} are
 * mirrors of the same content, in the order they are asked.
 */
public record Repository(String name, Format format, URI publicUrl, List<Upstream> upstreams) {

    public Repository {
        upstreams = List.copyOf(upstreams);
    }
}
