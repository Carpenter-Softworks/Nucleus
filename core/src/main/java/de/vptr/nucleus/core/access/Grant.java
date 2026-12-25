package de.vptr.nucleus.core.access;

import de.vptr.nucleus.core.store.ResourceKey;

/** That a request may read one repository. Only {@link AccessRules} makes one. */
public final class Grant implements Access {

    private final String repository;
    private final String client;

    Grant(final String repository, final String client) {
        this.repository = repository;
        this.client = client;
    }

    /** Whom to charge for a download: the token, or without one the client's address. */
    public String client() {
        return this.client;
    }

    /** Whether the resource is of the repository that this grant is for, by the repository's name. */
    public boolean covers(final ResourceKey key) {
        return this.repository.equals(key.repository());
    }
}
