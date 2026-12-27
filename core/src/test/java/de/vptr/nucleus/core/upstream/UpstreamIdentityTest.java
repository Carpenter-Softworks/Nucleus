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
        return new Upstream(URI.create(url), Optional.empty(), Set.of(), Set.of(), List.of(), List.of(), "a.example");
    }

    /**
     * A literal, computed outside the JDK over the UTF-8 bytes: a changed form or encoding would make every
     * installation fetch everything again.
     */
    @Test
    void keepsItsForm() throws GeneralSecurityException {
        assertEquals("b.example:8443#d3f74bb63ffb2764cfad1f3e530ce662",
                UpstreamIdentity.of(TestUpstream.loggingIn("https://b.example:8443/repo/", "reader", "pässwörd-€")));
    }

    @Test
    void changesWithUrlAndLogin() throws GeneralSecurityException {
        final var first = TestUpstream.loggingIn("https://a.example/path/", "reader", "secret");
        final var upstreams = List.of(first, TestUpstream.loggingIn("https://a.example/other/", "reader", "secret"),
                TestUpstream.loggingIn("https://a.example/path/", "writer", "secret"),
                TestUpstream.loggingIn("https://a.example/path/", "reader", "token"),
                mirror("https://a.example/path/"));

        final var identities = new ArrayList<String>();
        for (final var upstream : upstreams) {
            identities.add(UpstreamIdentity.of(upstream));
        }

        assertEquals(identities.getFirst(), UpstreamIdentity.of(first));
        assertEquals(upstreams.size(), Set.copyOf(identities).size());
        assertTrue(identities.stream().allMatch(text -> text.matches("a\\.example#[0-9a-f]{32}")),
                identities::toString);
    }

    /** Whatever else an upstream holds stays out, so that a change to it does not empty the cache. */
    @Test
    void changesWithNothingElse() throws GeneralSecurityException {
        final var plain = TestUpstream.loggingIn("https://a.example/path/", "reader", "secret");
        final var full = new Upstream(plain.url(), Optional.of(new Credentials("reader", new Secret("secret"), true)),
                Set.of("/files/"), Set.of("cdn.example"), TestUpstream.loopback(), List.of(TestUpstream.certificate()),
                "auth.example");

        assertEquals(UpstreamIdentity.of(plain), UpstreamIdentity.of(full));
    }
}
