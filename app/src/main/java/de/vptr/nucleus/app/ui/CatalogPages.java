package de.vptr.nucleus.app.ui;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import jakarta.inject.Singleton;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.repository.Repositories;
import de.vptr.nucleus.core.access.UiPass;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.store.Catalog;
import io.quarkus.arc.All;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import io.quarkus.qute.TemplateInstance;
import io.vertx.ext.web.RoutingContext;

/**
 * Answers the requests for the pages that show what the cache index holds. All that a page needs is read before its
 * response begins. A read that fails is not logged here: the {@link Catalog}'s index does that.
 */
@Singleton
class CatalogPages {

    /** The most characters a cursor may have. */
    private static final int MAX_AFTER = 1000;

    private final UiResponder responder;
    private final NucleusConfig config;
    private final List<Repositories<?>> repositories;
    private final Catalog catalog;
    private final Template cache;
    private final Template browse;

    CatalogPages(final UiResponder responder, final NucleusConfig config, @All final List<Repositories<?>> repositories,
            final Catalog catalog, @Location("cache.html") final Template cache,
            @Location("browse.html") final Template browse) {
        this.responder = responder;
        this.config = config;
        this.repositories = repositories;
        this.catalog = catalog;
        this.cache = cache;
        this.browse = browse;
    }

    /** Sends the page about what each repository holds. */
    void cache(final RoutingContext context, final UiPass pass) {
        this.send(context, pass,
                () -> Optional.of(this.cache.data("page", CachePage.of(this.config, this.upstreams(), this.catalog))));
    }

    /**
     * Sends one level of a repository's paths, after the name in the parameter {@code after} if the request has one. A
     * query with a broken escape never gets here: the server refuses it.
     *
     * @param path
     *            the request's checked path, which starts with {@link BrowsePage#ROOT}
     */
    void browse(final RoutingContext context, final UiPass pass, final String path) {
        final var after = Optional.ofNullable(context.request().getParam("after"));
        if (after.filter(name -> name.length() > MAX_AFTER || name.chars().anyMatch(Character::isISOControl))
                .isPresent()) {
            this.responder.text(context, Status.BAD_REQUEST, "The parameter \"after\" is not valid.");
            return;
        }
        this.send(context, pass, () -> BrowsePage.of(this.catalog, this.upstreams(), path, after)
                .map(page -> this.browse.data("page", page)));
    }

    /** What a page shows, read from the index; empty if there is no such page. */
    @FunctionalInterface
    private interface Reading {
        Optional<TemplateInstance> read() throws IOException;
    }

    private void send(final RoutingContext context, final UiPass pass, final Reading reading) {
        final Optional<TemplateInstance> page;
        try {
            page = reading.read();
        } catch (final IOException _) {
            this.responder.text(context, Status.SERVICE_UNAVAILABLE, "The cache index did not answer in time.");
            return;
        }
        page.ifPresentOrElse(found -> this.responder.page(context, pass, found.render()),
                () -> this.responder.notFound(context));
    }

    private Map<String, String> upstreams() {
        // Each format has its own bean, and no two hold the same name.
        return this.repositories.stream().flatMap(format -> format.upstreams().entrySet().stream())
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }
}
