package de.vptr.nucleus.app.fixture;

import de.vptr.nucleus.app.store.JdbcCatalogIndex;
import de.vptr.nucleus.core.store.Catalog;
import de.vptr.nucleus.core.store.CatalogIndex;

/** Deliberate violations of the catalog's fence, never scanned as production code. */
public final class CatalogBoundaryFixture {

    private CatalogBoundaryFixture() {
    }

    public static Object catalog(final Catalog catalog) {
        return catalog;
    }

    public static Object listing(final Catalog.Listing listing) {
        return listing;
    }

    public static Object catalogIndex(final CatalogIndex index) {
        return index;
    }

    public static Object holding(final CatalogIndex.Holding holding) {
        return holding;
    }

    /** Reaches the index without naming it. */
    public static Object catalogIndexViaSubtype(final JdbcCatalogIndex index) {
        return index;
    }
}
