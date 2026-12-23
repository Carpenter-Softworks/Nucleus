package de.vptr.nucleus.core.config;

import java.net.URI;
import java.util.Optional;

/** One mirror of a repository's content. The URL is in the same form as {@link Repository#publicUrl()}. */
public record Upstream(URI url, Optional<Credentials> credentials) {
}
