package de.vptr.nucleus.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NucleusConfigTest {

    private static final Upstream UPSTREAM =
            new Upstream(URI.create("https://upstream.example.net/"), Optional.empty());
    private static final NucleusConfig CONFIG = new NucleusConfig(
            List.of(repository("https://npm.example.org/"), repository("https://oci.example.org:8443/ghcr.io/")));

    @ParameterizedTest
    @CsvSource({ "npm.example.org, true", "NPM.Example.ORG, true", "npm.example.org:443, true",
            "npm.example.org:8443, false", "npm.example.org., false", "npm.example.org:, false", "example.org, false",
            "'npm.example.org, evil.example.com', false", "'', false", "oci.example.org:8443, true",
            "oci.example.org, false", "oci.example.org:443, false", "oci.example.org:8443:443, false" })
    void acceptsOnlyPublicHosts(final String host, final boolean accepted) {
        assertEquals(accepted, CONFIG.acceptsHost(List.of(host)));
    }

    @Test
    void refusesMissingAndRepeatedHost() {
        assertFalse(CONFIG.acceptsHost(List.of()));
        assertFalse(CONFIG.acceptsHost(List.of("npm.example.org", "npm.example.org")));
    }

    @Test
    void keepsItsOwnLists() {
        final var upstreams = new ArrayList<>(List.of(UPSTREAM));
        final var repositories = new ArrayList<>(
                List.of(new Repository("npm", Format.NPM, URI.create("https://npm.example.org/"), upstreams)));
        final var config = new NucleusConfig(repositories);
        upstreams.clear();
        repositories.clear();
        assertEquals(List.of(UPSTREAM), config.repositories().getFirst().upstreams());
    }

    private static Repository repository(final String publicUrl) {
        return new Repository("name", Format.OCI, URI.create(publicUrl), List.of(UPSTREAM));
    }
}
