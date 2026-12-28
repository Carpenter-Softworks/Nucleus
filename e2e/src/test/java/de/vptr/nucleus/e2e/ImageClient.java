package de.vptr.nucleus.e2e;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * A client of container registries, in a container that stays up and has no rights beyond an ordinary one's. Each
 * {@link #pull} has a directory of its own. It trusts the certificates that it is given, and no others.
 */
final class ImageClient {

    /** The clients, and the service of the image of each. */
    enum Kind {

        /** Docker Engine with the containerd image store. */
        DOCKER("docker", "docker"),
        /** Docker Engine with the image store of installations from before Docker 29. */
        DOCKER_OLDER("docker-older", "docker"),
        /** The containerd that a Docker Engine embeds, asked with {@code ctr}. */
        CONTAINERD("containerd", "docker"), PODMAN("podman", "podman"), CRANE("crane", "crane");

        private final String label;
        private final String service;

        Kind(final String label, final String service) {
            this.label = label;
            this.service = service;
        }
    }

    /** A login for one registry, named as the key of a Docker {@code config.json}: {@code host:port}. */
    record Login(String registry, String user, String password) {
    }

    private static final String CERTIFICATES = "/etc/e2e.pem";

    private static final String CONTAINERD = "/run/docker/containerd/containerd.sock";

    private final Kind kind;
    private final GenericContainer<?> container;

    /**
     * Starts the client's container. The certificates are PEM, and the options are further ones of the Docker daemon,
     * such as {@code --registry-mirror}.
     */
    ImageClient(final Network network, final Kind kind, final String certificates, final String... options) {
        this.kind = kind;
        this.container = new GenericContainer<>(DockerImageName.parse(Images.of(kind.service))).withNetwork(network)
                .withCopyToContainer(Transferable.of(certificates), CERTIFICATES)
                // The daemons and all four programs read it.
                .withEnv("SSL_CERT_FILE", CERTIFICATES);
        switch (kind) {
            case DOCKER, CONTAINERD -> this.daemon(List.of(options));
            case DOCKER_OLDER -> this.daemon(
                    Stream.concat(Stream.of("--storage-driver=vfs", "--feature", "containerd-snapshotter=false"),
                            Stream.of(options)).toList());
            case PODMAN -> this.container.withCommand("sleep", "infinity");
            default ->
                this.container.withCreateContainerCmdModifier(command -> command.withEntrypoint("/busybox/sleep"))
                        .withCommand("infinity");
        }
        Containers.start(this.container);
    }

    GenericContainer<?> container() {
        return this.container;
    }

    /** Pulls an image, which containerd and crane only fetch. */
    Execution pull(final String reference, final Optional<Login> login) throws IOException, InterruptedException {
        final var id = UUID.randomUUID().toString();
        final var directory = "/work/" + id;
        this.run("mkdir", "-p", directory + "/tmp");
        final var config = directory + "/config.json";
        login.ifPresent(one -> this.container.copyFileToContainer(Transferable.of("""
                {"auths":{"%s":{"auth":"%s"}}}""".formatted(one.registry(),
                Nucleus.base64(one.user() + ":" + one.password()))), config));
        final var command = new ArrayList<>(List.of("timeout", "60"));
        final var environment = Map.of("DOCKER_CONFIG", directory);
        final var variables = switch (this.kind) {
            case DOCKER, DOCKER_OLDER -> {
                if (this.kind == Kind.DOCKER) {
                    this.forget();
                }
                command.addAll(List.of("docker", "pull", reference));
                yield environment;
            }
            case CONTAINERD -> {
                command.addAll(List.of("ctr", "-a", CONTAINERD, "-n", id, "content", "fetch"));
                login.ifPresent(one -> command.addAll(List.of("-u", one.user() + ":" + one.password())));
                command.add(reference);
                yield environment;
            }
            case PODMAN -> {
                // Storage and state of its own: a second command that finds those of a first one crashes.
                command.addAll(List.of("podman", "--root", directory + "/root", "--runroot", directory + "/run",
                        "--tmpdir", directory + "/libpod", "pull", "--retry", "1", "--retry-delay", "1s"));
                login.ifPresent(_ -> command.addAll(List.of("--authfile", config)));
                command.add(reference);
                // The first is podman's own and undocumented: without it podman wants a user namespace, which an
                // ordinary container may not make.
                yield Map.of("_CONTAINERS_USERNS_CONFIGURED", "done", "STORAGE_DRIVER", "vfs", "TMPDIR",
                        directory + "/tmp");
            }
            case CRANE -> {
                command.addAll(List.of("/ko-app/crane", "pull", "--format=oci", reference, directory + "/image"));
                yield environment;
            }
        };
        return Execution.of(this.kind.label, this.container,
                ExecConfig.builder().command(command.toArray(String[]::new)).envVars(variables).build(), directory);
    }

    /**
     * Returns whether a pull ended as well as this client can. The two Docker Engines may not unpack a layer without
     * further rights: a good pull of theirs ends with that refusal and no other error.
     */
    boolean pulled(final Execution pull) {
        return switch (this.kind) {
            case DOCKER -> refusedToUnpack(pull, "failed to extract layer ");
            case DOCKER_OLDER -> refusedToUnpack(pull, "failed to register layer: unshare: ");
            case CONTAINERD, PODMAN, CRANE -> pull.exitCode() == 0;
        };
    }

    /** Returns whether the client has the layer of the image after this pull, with the right content. */
    boolean holds(final Execution pull, final OciImage image) throws IOException, InterruptedException {
        final var hex = image.layerDigest().substring("sha256:".length());
        return switch (this.kind) {
            // A Docker Engine keeps nothing of a layer that it cannot unpack: the containerd image store removes it
            // soon after the pull, the older store never has it. Either says this only after its own check of the
            // digest, and each pull downloads anew.
            case DOCKER, DOCKER_OLDER -> pull.output().contains(hex.substring(0, 12) + ": Download complete");
            case CONTAINERD -> this.stored(pull, image.layerDigest()).equals(Optional.of(hex));
            case PODMAN -> this.run("find", pull.directory() + "/root/vfs/dir", "-name", OciImage.MEMBER, "-exec",
                    "sha256sum", "{}", "+").contains(image.memberSha256());
            case CRANE -> pull.sha256("image/blobs/sha256/" + hex).equals(Optional.of(hex));
        };
    }

    private void daemon(final List<String> options) {
        final var flags = Stream.concat(
                Stream.of("--iptables=false", "--ip6tables=false", "--bridge=none", "--max-download-attempts=2"),
                options.stream()).toArray(String[]::new);
        this.container.withCreateContainerCmdModifier(command -> command.withEntrypoint("dockerd")).withCommand(flags)
                .waitingFor(Wait.forSuccessfulCommand("docker info"));
    }

    /**
     * Removes what the containerd image store still has of earlier pulls. It removes that some time after a failed
     * pull, and a pull before then would not download it, and so say nothing about it.
     */
    private void forget() throws IOException, InterruptedException {
        this.run("sh", "-c", "ctr -a \"$0\" -n moby content ls -q | xargs -r ctr -a \"$0\" -n moby content rm",
                CONTAINERD);
    }

    private static boolean refusedToUnpack(final Execution pull, final String refusal) {
        final var errors =
                pull.output().lines().filter(line -> line.contains("failed") || line.contains("rror")).toList();
        return pull.exitCode() == 1 && errors.size() == 1 && errors.getFirst().startsWith(refusal)
                && errors.getFirst().endsWith("operation not permitted");
    }

    /**
     * Returns the SHA-256 of a blob that {@code ctr} fetched, in containerd's store, or nothing if it is not there. The
     * namespace of a pull is the name of its directory.
     */
    private Optional<String> stored(final Execution pull, final String digest)
            throws IOException, InterruptedException {
        final var namespace = pull.directory().substring(pull.directory().lastIndexOf('/') + 1);
        // To a file, since the output of an exec is read as text.
        this.run("sh", "-c", "ctr -a \"$0\" -n \"$1\" content get \"$2\" >\"$3\"", CONTAINERD, namespace, digest,
                pull.directory() + "/layer");
        return pull.sha256("layer");
    }

    /** Runs a command in the container and returns its standard output. */
    private String run(final String... command) throws IOException, InterruptedException {
        return this.container.execInContainer(command).getStdout();
    }
}
