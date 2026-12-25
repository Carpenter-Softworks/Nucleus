package de.vptr.nucleus.core.upstream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import de.vptr.nucleus.core.config.Credentials;
import de.vptr.nucleus.core.config.Secret;
import de.vptr.nucleus.core.config.Upstream;

class UpstreamIdentityTest {

    private static Upstream mirror(final String url) {
        return new Upstream(URI.create(url), Optional.empty(), Set.of(), List.of(), List.of());
    }

    private static Upstream mirror(final String url, final String user, final String password) {
        return new Upstream(URI.create(url), Optional.of(new Credentials(user, new Secret(password))), Set.of(),
                List.of(), List.of());
    }

    /**
     * A literal, computed outside the JDK over the UTF-8 bytes: a changed form or encoding would make every
     * installation fetch everything again.
     */
    @Test
    void keepsItsForm() throws GeneralSecurityException {
        final var mirrors = List.of(mirror("https://a.example/maven2/"),
                mirror("https://b.example:8443/repo/", "reader", "pässwörd-€"));

        assertEquals("a.example+1#5b5fbe3a7d627082f4c3f2c6cddeaf57", UpstreamIdentity.of(mirrors));
    }

    @Test
    void changesWithUrlLoginAndOrder() throws GeneralSecurityException {
        final var first = mirror("https://a.example/path/", "reader", "secret");
        final var second = mirror("https://b.example/");
        final var lists = List.of(List.of(first), List.of(mirror("https://a.example/other/", "reader", "secret")),
                List.of(mirror("https://a.example/path/", "writer", "secret")),
                List.of(mirror("https://a.example/path/", "reader", "token")), List.of(first, second),
                List.of(second, first));

        final var identities = new ArrayList<String>();
        for (final var mirrors : lists) {
            identities.add(UpstreamIdentity.of(mirrors));
        }

        assertEquals(identities.getFirst(), UpstreamIdentity.of(List.of(first)));
        assertEquals(lists.size(), Set.copyOf(identities).size());
        assertTrue(identities.stream().allMatch(text -> text.matches("[ab]\\.example(\\+1)?#[0-9a-f]{32}")),
                identities::toString);
    }
}
