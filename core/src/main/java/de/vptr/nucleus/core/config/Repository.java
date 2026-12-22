package de.vptr.nucleus.core.config;

import java.net.URI;
import java.util.List;

/**
 * One cached repository. Links to it are built from {@code publicUrl}, whose path ends in a slash; {@code upstreams}
 * are mirrors of the same content, in the order they are asked.
 */
public record Repository(String name, Format format, URI publicUrl, List<Upstream> upstreams) {

    public Repository {
        upstreams = List.copyOf(upstreams);
    }
}
