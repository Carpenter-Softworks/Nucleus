package de.vptr.nucleus.app.ui;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import jakarta.inject.Singleton;
import jakarta.ws.rs.core.HttpHeaders;

import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.repository.Repositories;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.fill.FillLimits;
import de.vptr.nucleus.core.store.Recovered;
import io.quarkus.arc.All;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import io.vertx.ext.web.RoutingContext;

/** Answers the requests for the UI's host. */
@Singleton
public class UiPages {

    private final UiCheck check;
    private final UiResponder responder;
    private final NucleusConfig config;
    private final List<Repositories<?>> repositories;
    private final FillResponder fills;
    private final FillLimits limits;
    private final Recovered recovered;
    private final Template status;
    private final CatalogPages catalog;

    UiPages(final UiCheck check, final UiResponder responder, final NucleusConfig config,
            @All final List<Repositories<?>> repositories, final FillResponder fills, final FillLimits limits,
            final Recovered recovered, @Location("status.html") final Template status, final CatalogPages catalog) {
        this.check = check;
        this.responder = responder;
        this.config = config;
        this.repositories = repositories;
        this.fills = fills;
        this.limits = limits;
        this.recovered = recovered;
        this.status = status;
        this.catalog = catalog;
    }

    /**
     * Answers a GET or HEAD request for the UI's host and returns when the response is over, so it must not run on the
     * event loop. Without the proxy's proof, every path gets the same refusal.
     *
     * @param path
     *            the request's checked path, with its leading slash
     * @param address
     *            the client's network address, for the log
     */
    public void answer(final RoutingContext context, final HttpHeaders headers, final String path,
            final String address) {
        this.check.check(context, headers, address).ifPresent(pass -> {
            switch (path) {
                case "/" -> this.responder.page(context, pass, this.statusPage());
                case "/cache" -> this.catalog.cache(context, pass);
                case "/assets/ui.css" -> this.responder.stylesheet(context, pass);
                case final String below when below.startsWith(BrowsePage.ROOT) ->
                    this.catalog.browse(context, pass, below);
                default -> this.responder.notFound(context);
            }
        });
    }

    private String statusPage() {
        // Each format has its own bean, and no two hold the same name.
        final var health = this.repositories.stream().flatMap(format -> format.health().entrySet().stream())
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        final var page = StatusPage.of(this.config, health,
                Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()), this.fills.runningFills(),
                this.limits.fills(), this.recovered);
        return this.status.data("page", page).render();
    }
}
