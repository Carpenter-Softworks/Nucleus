package de.vptr.nucleus.e2e;

import java.util.Locale;

/**
 * A format of nucleus's repositories, and what differs between the formats in the configuration that {@link Nucleus}
 * gets. Each has one repository for each {@link Behaviour} and one that needs a token.
 */
enum Format {

    MAVEN("nucleus:8080"), NVD("nucleus:8080") {
        // A directory of its own: the names of the feeds are fixed, and tests count the requests for them.
        @Override
        String restrictedFiles() {
            return this.restricted() + "/";
        }
    },
    NPM(Registry.ADDRESS), PYPI(Registry.ADDRESS), P2(Registry.ADDRESS), OCI(Registry.IMAGES, Registry.MIXED) {
        @Override
        String keys(final Behaviour behaviour) {
            // Further keys of the upstream, which ends the repository.
            return behaviour == Behaviour.CHALLENGED ? """
                    tokenHost: 'tokens:%d'
                    credentials:
                      username: %s
                      password: {env: UPSTREAM_PASSWORD}
                      readsOnlyPublic: true
                    """.formatted(UpstreamServer.PORT, UpstreamServer.USER).indent(8) : this.keys();
        }

        @Override
        String requestPath(final String repository, final String file) {
            return "/v2" + super.requestPath(repository, file);
        }
    },
    APT("nucleus:8080") {
        // The ttl is so short that a test can wait it out and see nucleus ask for an InRelease again, and long enough
        // that it does not pass within one update: nucleus cuts times to whole seconds.
        @Override
        String keys() {
            return "    ttl: 5 seconds\n";
        }

        @Override
        String keys(final Behaviour behaviour) {
            return behaviour == Behaviour.PLAIN
                    ? this.keys() + "    deniedPaths: [" + Nucleus.APT_DENIED_PACKAGE + "]\n" : this.keys();
        }
    };

    private final String host;
    private final String restrictedHost;

    Format(final String host) {
        this(host, host);
    }

    Format(final String host, final String restrictedHost) {
        this.host = host;
        this.restrictedHost = restrictedHost;
    }

    /** Returns the format's name in the configuration. */
    String label() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** Returns the name of the repository whose upstream behaves this way. */
    String repository(final Behaviour behaviour) {
        return this.label() + "-" + behaviour.segment();
    }

    /** Returns the name of the repository that is read with the token only. */
    String restricted() {
        return this.label() + "-restricted";
    }

    /** Returns the host of the {@code publicUrl} of the repositories that the behaviours name. */
    String host() {
        return this.host;
    }

    /** Returns the host of the {@code publicUrl} of the restricted repository. */
    String restrictedHost() {
        return this.restrictedHost;
    }

    /**
     * Returns the directory below {@code plain/} where the restricted repository has its files upstream: empty, or
     * ending in a slash.
     */
    String restrictedFiles() {
        return "";
    }

    /** Returns the further lines of every repository of the format. */
    String keys() {
        return "";
    }

    /** Returns the further lines of the repository whose upstream behaves this way. */
    String keys(final Behaviour behaviour) {
        return this.keys();
    }

    /** Returns the path of a request for a file of a repository. */
    String requestPath(final String repository, final String file) {
        return "/" + repository + "/" + file;
    }
}
