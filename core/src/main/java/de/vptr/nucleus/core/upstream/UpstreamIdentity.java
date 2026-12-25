package de.vptr.nucleus.core.upstream;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import de.vptr.nucleus.core.config.Upstream;

/**
 * The text that names an upstream in the cache key: its host, {@code #} and a hash over URL, user name and password.
 * <p>
 * The text ends up in the database, where whoever reads it could try passwords against the hash. The hash is slow on
 * purpose, so that each try costs. A change to this form makes every installation fetch everything again.
 */
final class UpstreamIdentity {

    private static final int ROUNDS = 600_000;
    private static final int BITS = 128;

    private UpstreamIdentity() {
    }

    static String of(final Upstream upstream) throws GeneralSecurityException {
        final var name = upstream.url().getRawAuthority();
        // The configuration refuses line feeds in all three, so different upstreams give different texts.
        final var password = (upstream.url() + "\n"
                + upstream.credentials().map(login -> login.username() + "\n" + login.password().reveal()).orElse(""))
                .toCharArray();
        // The JDK's PBKDF2 hashes the characters as UTF-8.
        final var spec = new PBEKeySpec(password, name.getBytes(StandardCharsets.UTF_8), ROUNDS, BITS);
        final var factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return name + "#" + HexFormat.of().formatHex(factory.generateSecret(spec).getEncoded());
    }
}
