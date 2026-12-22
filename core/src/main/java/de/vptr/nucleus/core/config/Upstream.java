package de.vptr.nucleus.core.config;

import java.net.URI;
import java.util.Optional;

/** One mirror of a repository's content. The URL's path ends in a slash. */
public record Upstream(URI url, Optional<Credentials> credentials) {
}
