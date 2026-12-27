package de.vptr.nucleus.app;

import java.util.Map;
import java.util.Objects;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response.Status;

import de.vptr.nucleus.app.fill.FillResponder;
import de.vptr.nucleus.app.maven.MavenRepositories;
import de.vptr.nucleus.app.npm.NpmRepositories;
import de.vptr.nucleus.app.nvd.NvdRepositories;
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
 * Serves the content of the Maven, npm, NVD, p2 and PyPI repositories, which the {@code Host} header and the path name;
 * other formats are not served yet. A checksum file of Maven's metadata is answered with a checksum that is computed
 * from the stored metadata. A GET method, which Quarkus REST calls for HEAD too.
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
    private final P2Repositories p2Repositories;
    private final PypiRepositories pypiRepositories;
    private final FillResponder responder;
    private final UiPages ui;

    /** Serves the repositories of the configuration, and the UI if it has one. */
    public RepositoryEndpoint(final NucleusConfig config, final AccessCheck access,
            final MavenRepositories mavenRepositories, final NpmRepositories npmRepositories,
            final NvdRepositories nvdRepositories, final P2Repositories p2Repositories,
            final PypiRepositories pypiRepositories, final FillResponder responder, final UiPages ui) {
        this.config = config;
        this.access = access;
        this.mavenRepositories = mavenRepositories;
        this.npmRepositories = npmRepositories;
        this.nvdRepositories = nvdRepositories;
        this.p2Repositories = p2Repositories;
        this.pypiRepositories = pypiRepositories;
        this.responder = responder;
        this.ui = ui;
    }

    /**
     * Sends the file, or the checksum that it stands for, or an empty 404 if the request names none that nucleus
     * serves. A request that may not read the repository it names is refused before the file is looked at. A request
     * for the UI's host gets what {@link UiPages} answers.
     */
    // The hyphen: no Java parameter can have this name, so Quarkus REST cannot fill one with the unchecked path.
    @GET
    @Path("{request-path:.*}")
    @RunOnVirtualThread
    public void get(@Context final HttpHeaders headers, @Context final RoutingContext context) {
        final var path = PathFilter.path(context);
        // Not host(), which would let a client with a made-up address choose whose share it uses.
        final var address = Objects.requireNonNullElse(context.request().remoteAddress().hostAddress(), "unknown");
        final var host = headers.getRequestHeader(HttpHeaders.HOST);
        if (this.config.isUi(host)) {
            this.ui.answer(context, headers, path, address);
            return;
        }
        this.config.find(host, path).ifPresentOrElse(
                repository -> this.access.check(context, headers, repository, address)
                        .ifPresent(grant -> this.send(headers, context, grant, repository, path)),
                () -> FillResponder.refuse(context, Status.NOT_FOUND));
    }

    private void send(final HttpHeaders headers, final RoutingContext context, final Grant grant,
            final Repository repository, final String path) {
        final var below = path.substring(repository.publicUrl().getRawPath().length());
        // A later format is added here. A repository of a served format is among those of its format.
        switch (repository.format()) {
            case MAVEN -> {
                final var maven = this.mavenRepositories.get(repository.name());
                MavenFile.of(below).ifPresentOrElse(file -> {
                    final var resource = maven.resource(file);
                    final var source = maven.source(file);
                    file.computedChecksum().ifPresentOrElse(
                            algorithm -> this.responder.sendChecksum(context, grant, resource, source, algorithm),
                            () -> this.responder.send(context, grant, resource, source, Map.of()));
                }, () -> FillResponder.refuse(context, Status.NOT_FOUND));
            }
            case NPM -> {
                final var npm = this.npmRepositories.get(repository.name());
                NpmFile.of(below, accept(headers)).ifPresentOrElse(
                        file -> this.responder.send(context, grant, npm.resource(file), npm.source(file),
                                file instanceof NpmFile.Metadata ? BY_ACCEPT : Map.of()),
                        () -> FillResponder.refuse(context, Status.NOT_FOUND));
            }
            case NVD -> this.nvdRepositories.send(context, grant, repository.name(), below);
            case P2 -> this.p2Repositories.send(context, grant, repository.name(), below);
            case PYPI -> {
                final var pypi = this.pypiRepositories.get(repository.name());
                PypiFile.of(below, accept(headers)).ifPresentOrElse(
                        file -> this.responder.send(context, grant, pypi.resource(file), pypi.source(file),
                                file instanceof PypiFile.Page ? BY_ACCEPT : Map.of()),
                        () -> FillResponder.refuse(context, Status.NOT_FOUND));
            }
            default -> FillResponder.refuse(context, Status.NOT_FOUND);
        }
    }

    /** All values of the request's {@code Accept}, joined by commas; empty if there is none. */
    private static String accept(final HttpHeaders headers) {
        return String.join(",", headers.getRequestHeader(HttpHeaders.ACCEPT));
    }
}
