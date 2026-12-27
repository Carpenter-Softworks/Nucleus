package de.vptr.nucleus.app;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.maven.MavenRepositories;
import de.vptr.nucleus.app.npm.NpmRepositories;
import de.vptr.nucleus.app.nvd.NvdRepositories;
import de.vptr.nucleus.app.oci.OciRepositories;
import de.vptr.nucleus.app.p2.P2Repositories;
import de.vptr.nucleus.app.pypi.PypiRepositories;
import de.vptr.nucleus.app.ui.UiPages;
import de.vptr.nucleus.core.access.Grant;
import de.vptr.nucleus.core.config.NucleusConfig;
import de.vptr.nucleus.core.config.Repository;
import de.vptr.nucleus.core.maven.MavenFile;
import de.vptr.nucleus.core.npm.NpmFile;
import de.vptr.nucleus.core.pypi.PypiFile;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.ext.web.RoutingContext;

/**
 * Serves the content of the configured repositories, which the {@code Host} header and the path name. A checksum file
 * of Maven's metadata is answered with a checksum that is computed from the stored metadata. A GET method, which
 * Quarkus REST calls for HEAD too.
 *
 * <p>
 * On a host with an OCI repository, {@code /v2/} is answered as a registry does. If an OCI repository of the host needs
 * a token, it asks for a login, see {@link AccessCheck#admits}; else everyone gets a 200. That answer names no
 * repository and therefore gives no {@link Grant}.
 *
 * <p>
 * It is also the one endpoint of the web UI: a request for the UI's host goes to {@link UiPages} before any repository
 * is looked for (ADR-37).
 */
@Path("")
public class RepositoryEndpoint {

    /** For a response whose representation the request's {@code Accept} chose. */
    private static final Map<String, String> BY_ACCEPT = Map.of(HttpHeaders.VARY, HttpHeaders.ACCEPT);

    private final NucleusConfig config;
    private final AccessCheck access;
    private final MavenRepositories mavenRepositories;
    private final NpmRepositories npmRepositories;
    private final NvdRepositories nvdRepositories;
    private final OciRepositories ociRepositories;
    private final P2Repositories p2Repositories;
    private final PypiRepositories pypiRepositories;
    private final FillResponder responder;
    private final UiPages ui;

    /** Serves the repositories of the configuration, and the UI if it has one. */
    public RepositoryEndpoint(final NucleusConfig config, final AccessCheck access,
            final MavenRepositories mavenRepositories, final NpmRepositories npmRepositories,
            final NvdRepositories nvdRepositories, final OciRepositories ociRepositories,
            final P2Repositories p2Repositories, final PypiRepositories pypiRepositories, final FillResponder responder,
            final UiPages ui) {
        this.config = config;
        this.access = access;
        this.mavenRepositories = mavenRepositories;
        this.npmRepositories = npmRepositories;
        this.nvdRepositories = nvdRepositories;
        this.ociRepositories = ociRepositories;
        this.p2Repositories = p2Repositories;
        this.pypiRepositories = pypiRepositories;
        this.responder = responder;
        this.ui = ui;
    }

    /**
     * Sends the file, or the checksum that it stands for, or an empty 404 if the request names none that nucleus
     * serves. A request that may not read the repository it names is refused before the file is looked at. A request
     * for the UI's host gets what {@link UiPages} answers. The {@code /v2/} of a host with an OCI repository names no
     * file, see above.
     */
    // The hyphen: no Java parameter can have this name, so Quarkus REST cannot fill one with the unchecked path.
    @GET
    @Path("{request-path:.*}")
    @RunOnVirtualThread
    public void get(@Context final HttpHeaders headers, @Context final RoutingContext context) {
        final var path = PathFilter.path(context);
        // Not host(), which would let a client with a made-up address choose whose share it uses.
        final var address = Objects.requireNonNullElse(context.request().remoteAddress().hostAddress(), "unknown");
        final var hosts = headers.getRequestHeader(HttpHeaders.HOST);
        if (this.config.isUi(hosts)) {
            this.ui.answer(context, headers, path, address);
            return;
        }
        final var registry = "/v2/".equals(path) ? this.config.ociOn(hosts) : List.<Repository>of();
        if (!registry.isEmpty()) {
            // On a refusal too.
            context.response().putHeader("Docker-Distribution-API-Version", "registry/2.0");
            if (this.access.admits(context, headers, registry, address)) {
                FillResponder.answer(context, Status.OK, Optional.of("{}"));
            }
            return;
        }
        this.config.find(hosts, path).ifPresentOrElse(
                repository -> this.access.check(context, headers, repository, address)
                        .ifPresent(grant -> this.send(headers, context, grant, repository, path)),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }

    private void send(final HttpHeaders headers, final RoutingContext context, final Grant grant,
            final Repository repository, final String path) {
        final var below = path.substring(repository.requestPath().length());
        // An expression, so that it does not compile while a format is missing here.
        final Runnable sending = switch (repository.format()) {
            case MAVEN -> () -> {
                final var maven = this.mavenRepositories.get(repository.name());
                MavenFile.of(below).ifPresentOrElse(file -> {
                    final var resource = maven.resource(file);
                    final var source = maven.source(file);
                    file.computedChecksum().ifPresentOrElse(
                            algorithm -> this.responder.sendChecksum(context, grant, resource, source, algorithm),
                            () -> this.responder.send(context, grant, resource, source, Map.of()));
                }, () -> FillResponder.refuse(context, Status.NOT_FOUND));
            };
            case NPM -> () -> {
                final var npm = this.npmRepositories.get(repository.name());
                NpmFile.of(below, accept(headers)).ifPresentOrElse(
                        file -> this.responder.send(context, grant, npm.resource(file), npm.source(file),
                                file instanceof NpmFile.Metadata ? BY_ACCEPT : Map.of()),
                        () -> FillResponder.refuse(context, Status.NOT_FOUND));
            };
            case NVD -> () -> this.nvdRepositories.send(context, grant, repository.name(), below);
            case OCI -> () -> this.ociRepositories.send(context, grant, repository.name(), below);
            case P2 -> () -> this.p2Repositories.send(context, grant, repository.name(), below);
            case PYPI -> () -> {
                final var pypi = this.pypiRepositories.get(repository.name());
                PypiFile.of(below, accept(headers)).ifPresentOrElse(
                        file -> this.responder.send(context, grant, pypi.resource(file), pypi.source(file),
                                file instanceof PypiFile.Page ? BY_ACCEPT : Map.of()),
                        () -> FillResponder.refuse(context, Status.NOT_FOUND));
            };
        };
        sending.run();
    }

    /** All values of the request's {@code Accept}, joined by commas; empty if there is none. */
    private static String accept(final HttpHeaders headers) {
        return String.join(",", headers.getRequestHeader(HttpHeaders.ACCEPT));
    }
}
