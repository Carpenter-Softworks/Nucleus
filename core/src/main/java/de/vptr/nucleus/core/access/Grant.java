package de.vptr.nucleus.core.access;

import de.vptr.nucleus.core.store.ResourceKey;

/** That a request may read one repository. Only {@link AccessRules} makes one. */
public final class Grant implements Access {

    private final String repository;
    private final String client;
    private final boolean restricted;

    Grant(final String repository, final String client, final boolean restricted) {
        this.repository = repository;
        this.client = client;
        this.restricted = restricted;
    }

    /** Whom to charge for a download: the token's name, or without a token the client's address. It is logged. */
    public String client() {
        return this.client;
    }

    /** Whether the repository needs a token, so that no shared cache may hand its content on. */
    public boolean isRestricted() {
        return this.restricted;
    }

    /** Whether the resource is of the repository that this grant is for, by the repository's name. */
    public boolean covers(final ResourceKey key) {
        return this.repository.equals(key.repository());
    }
}
