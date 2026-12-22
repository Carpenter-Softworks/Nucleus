package de.vptr.nucleus.app;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

import de.vptr.nucleus.core.config.NucleusConfig;

/** Stands in for the metadata endpoints to come: answers with a link built the way they must build theirs. */
@Path("link")
public class LinkResource {

    private final NucleusConfig config;

    public LinkResource(final NucleusConfig config) {
        this.config = config;
    }

    @GET
    public String link() {
        return this.config.repositories().getFirst().publicUrl().resolve("left-pad/-/left-pad-1.3.0.tgz").toString();
    }
}
