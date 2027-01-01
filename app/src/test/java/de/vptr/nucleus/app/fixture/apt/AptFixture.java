package de.vptr.nucleus.app.fixture.apt;

import de.vptr.nucleus.app.fixture.npm.NpmFixture;
import de.vptr.nucleus.core.fill.BlobReader;
import de.vptr.nucleus.core.fill.BlobRequest;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;
import de.vptr.nucleus.core.store.Catalog;
import de.vptr.nucleus.core.store.ListedDigests;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.ResourceKey;

/**
 * A format that uses another, which uses it in turn, and that reaches past the front of the store. Never scanned as
 * production code and never run.
 */
public final class AptFixture {

    private AptFixture() {
    }

    public static Object otherFormat() {
        return NpmFixture.otherFormat();
    }

    public static Object blobStore(final BlobStore store) {
        return store;
    }

    public static Object cacheIndex(final CacheIndex index) {
        return index;
    }

    public static Object cacheFills(final CacheFills fills) {
        return fills;
    }

    public static Object blobRequest(final BlobRequest request) {
        return request;
    }

    public static Object blobReader(final BlobReader reader) {
        return reader;
    }

    public static Object catalog(final Catalog catalog) {
        return catalog;
    }

    /** No violation: a format names its resources. */
    public static Object resource(final Resource resource) {
        return resource;
    }

    /** No violation either. */
    public static Object resourceKey(final ResourceKey key) {
        return key;
    }

    /** No violation either: apt's adapter asks it for digests. */
    public static Object listedDigests(final ListedDigests digests) {
        return digests;
    }
}
