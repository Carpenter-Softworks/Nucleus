package de.vptr.nucleus.app.fixture;

import de.vptr.nucleus.app.store.JdbcCacheIndex;
import de.vptr.nucleus.core.fill.BlobReader;
import de.vptr.nucleus.core.fill.BlobRequest;
import de.vptr.nucleus.core.fill.CacheFills;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheIndex;

/** Deliberate violations of the access fence, never scanned as production code. */
public final class AccessBoundaryFixture {

    private AccessBoundaryFixture() {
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

    public static Object blobStore(final BlobStore store) {
        return store;
    }

    public static Object cacheIndex(final CacheIndex index) {
        return index;
    }

    /** Reaches the index without naming it. */
    public static Object cacheIndexViaSubtype(final JdbcCacheIndex index) {
        return index;
    }
}
