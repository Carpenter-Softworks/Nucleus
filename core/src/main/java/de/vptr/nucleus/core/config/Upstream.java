package de.vptr.nucleus.core.config;

import java.net.URI;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * One mirror of a repository's content. The URL is in the same form as {@link Repository#publicUrl()}.
 * {@code allowedHosts} are the other hosts it may send downloads to, over https only, each as {@code host} or
 * {@code host:port} in lower case and without {@code :443}. {@code credentialPaths} are further paths on the URL's
 * host, each with a leading and a trailing slash, below which a link that a document of this mirror names gets the
 * login too. {@code privateAddresses} are the ranges it may be reached at although they are not public.
 * {@code authorities} are the CA certificates that replace the public ones; when it is empty, the JVM's apply. Both
 * hold for the allowed hosts and {@code tokenHost} as well. {@code tokenHost} is the only host at which tokens are
 * asked for, in the same form as an allowed host; it is often the URL's own.
 */
public record Upstream(URI url, Optional<Credentials> credentials, Set<String> credentialPaths,
        Set<String> allowedHosts, List<AddressRange> privateAddresses, List<X509Certificate> authorities,
        String tokenHost) {

    /** Keeps copies of the collections. */
    public Upstream {
        credentialPaths = Set.copyOf(credentialPaths);
        allowedHosts = Set.copyOf(allowedHosts);
        privateAddresses = List.copyOf(privateAddresses);
        authorities = List.copyOf(authorities);
    }
}
