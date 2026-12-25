package de.vptr.nucleus.core.upstream;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import de.vptr.nucleus.core.config.Upstream;

/**
 * The text that names a repository's mirrors in the cache key: the first mirror's host, {@code +n} if {@code n} more
 * follow, {@code #} and a hash over URL, user name and password of each, in order.
 * <p>
 * The text ends up in the log and the database, where whoever reads it could try passwords against the hash. The hash
 * is slow on purpose, so that each try costs. A change to this form makes every installation fetch everything again.
 */
final class UpstreamIdentity {

    private static final int ROUNDS = 600_000;
    private static final int BITS = 128;

    private UpstreamIdentity() {
    }

    static String of(final List<Upstream> upstreams) throws GeneralSecurityException {
        final var more = upstreams.size() - 1;
        final var name = upstreams.getFirst().url().getRawAuthority() + (more == 0 ? "" : "+" + more);
        // The configuration refuses line feeds in all three, so different mirrors give different texts.
        final var password = upstreams.stream()
                .map(upstream -> upstream.url() + "\n" + upstream.credentials()
                        .map(login -> login.username() + "\n" + login.password().reveal()).orElse("\n") + "\n")
                .collect(Collectors.joining()).toCharArray();
        // Copies the characters. The JDK's PBKDF2 hashes them as UTF-8.
        final var spec = new PBEKeySpec(password, name.getBytes(StandardCharsets.UTF_8), ROUNDS, BITS);
        Arrays.fill(password, '\0');
        try {
            final var factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return name + "#" + HexFormat.of().formatHex(factory.generateSecret(spec).getEncoded());
        } finally {
            spec.clearPassword();
        }
    }
}
