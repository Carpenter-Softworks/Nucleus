package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import de.vptr.nucleus.e2e.ImageClient.Kind;
import de.vptr.nucleus.e2e.ImageClient.Login;

/** Real container clients against nucleus, with images that the tests generate. */
class OciIT {

    /** Enough for half of it to be more than the 1 MiB that {@link ImageClient#receives} looks for. */
    private static final int LARGE = 6 << 20;

    private static final String NO_LOGIN = "no basic auth credentials";

    /** How nucleus's line about a layer with a wrong byte starts. */
    private static final String WRONG_BYTE = "Security event, no content: UntrustedContentException";

    private static ImageStack<Kind> stack;

    @BeforeAll
    static void start() throws IOException, InterruptedException, ExecutionException {
        stack = ImageStack.start(List.of(Kind.values()),
                (network, kind, certificates) -> new ImageClient(network, kind, certificates));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void pullsByTagAndByDigest(final Kind kind) throws IOException, InterruptedException {
        assertPullsOnce(kind, OciImage::of);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void pullsManifestListOfDocker(final Kind kind) throws IOException, InterruptedException {
        assertPullsOnce(kind, OciImage::ofDocker);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void pullsSingleManifestOfDocker(final Kind kind) throws IOException, InterruptedException {
        assertPullsOnce(kind, OciImage::ofDockerSingle);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void pullsImageThatEmbedsItsConfiguration(final Kind kind) throws IOException, InterruptedException {
        final var images = new ArrayList<OciImage>();

        assertPullsOnce(kind, () -> {
            images.add(OciImage.ofEmbedding());
            return images.getLast();
        });

        if (kind == Kind.CONTAINERD || kind == Kind.CRANE) {
            // They ask for no blob but the layer, which shows that the manifest really embeds the configuration.
            final var requests = stack.upstream().requests();
            images.forEach(image -> assertEquals(List.of(image.layerDigest()),
                    requests.stream().filter(line -> line.contains(image.name() + "/blobs/"))
                            .map(line -> line.substring(line.lastIndexOf('/') + 1)).toList()));
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void refusesDeniedImage(final Kind kind) throws IOException, InterruptedException {
        final var image = stack.published(OciImage.below("denied"));

        final var pull = stack.client(kind).pull(reference(Nucleus.OCI_DENIED, image), Optional.empty());

        assertRefused(kind, pull, image);
        stack.assertAnswered(Nucleus.OCI_DENIED + "/", image, 403);
        assertEquals(List.of(),
                stack.upstream().requests().stream().filter(line -> line.contains(image.name())).toList(),
                pull.output());
    }

    /**
     * nucleus never sends a whole wrong layer, so only this shows that the clients compare the digest, and that the
     * Docker Engines do so before they unpack, which {@link ImageClient#pulled} rests on.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void refusesLayerWithAnotherDigest(final Kind kind) throws IOException, InterruptedException {
        for (final var made : List.of(OciImage.of(), OciImage.ofDocker())) {
            final var image = stack.published(made);
            final var layer = Objects.requireNonNull(image.files().get(image.layerPath())).clone();
            layer[layer.length - 1] ^= 1;
            stack.upstream().publish(image.layerPath(), layer);

            final var pull = stack.client(kind).pull(ImageStack.ELSEWHERE + "/" + image.name() + ":" + OciImage.TAG,
                    Optional.empty());

            assertRefused(kind, pull, image);
            final var mismatch = switch (kind) {
                case DOCKER, CONTAINERD -> "unexpected commit digest";
                case DOCKER_OLDER -> "filesystem layer verification failed";
                case PODMAN -> "Digest did not match";
                case CRANE -> "error verifying sha256 checksum";
            };
            assertTrue(pull.output().contains(mismatch), pull.output());
            // Neither a cut-off nor the refusal of a Docker Engine to unpack.
            assertFalse(pull.output().contains("unexpected EOF") || pull.output().contains("operation not permitted"),
                    pull.output());
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void cutsOffWrongByte(final Kind kind) throws IOException, InterruptedException {
        assertCutOff(kind, OciImage.of(), Behaviour.CORRUPT, WRONG_BYTE);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void cutsOffWrongByteInImageOfDocker(final Kind kind) throws IOException, InterruptedException {
        assertCutOff(kind, OciImage.ofDocker(), Behaviour.CORRUPT, WRONG_BYTE);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void cutsOffWhatTheUpstreamCutsShort(final Kind kind) throws IOException, InterruptedException {
        assertCutOff(kind, OciImage.of(), Behaviour.TRUNCATED, "No content: BrokenBodyException");
    }

    /**
     * All but crane ask for the rest with a range and get everything with a 200, since nucleus sends content that it
     * has not verified whole. containerd and docker take it, docker's older store with a further request. podman fails
     * for it, so it needs a second pull, as crane does.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void downloadsAgainAfterInterruption(final Kind kind) throws IOException, InterruptedException {
        final var image = stack.published(OciImage.of());

        final var reference = reference(Nucleus.oci(Behaviour.INTERRUPTED), image);
        var last = stack.client(kind).pull(reference, Optional.empty());
        if (kind == Kind.CRANE || kind == Kind.PODMAN) {
            assertRefused(kind, last, image);
            assertEquals(kind == Kind.PODMAN, last.output().contains("server did not process a Range: header"),
                    last.output());
            last = stack.client(kind).pull(reference, Optional.empty());
        }

        stack.assertPulled(kind, last, image);
        // Once cut off and once whole: nucleus kept nothing of the first.
        assertEquals(2, stack.upstream().asked(Behaviour.INTERRUPTED, image.layerPath()), last.output());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void readsRestrictedRepositoryWithTokenOnly(final Kind kind) throws IOException, InterruptedException {
        final var image = stack.published(OciImage.of());
        final var reference = Registry.MIXED + "/" + Nucleus.OCI_RESTRICTED + "/" + image.name() + ":" + OciImage.TAG;

        // Refused first: the layer that some clients keep would hide a download.
        final var refused = stack.client(kind).pull(reference, Optional.empty());
        final var allowed = stack.client(kind).pull(reference, Optional.of(login(stack.nucleus().token())));

        assertRefused(kind, refused, image);
        assertTrue(refused.output().contains(NO_LOGIN) || refused.output().contains("UNAUTHORIZED")
                || refused.output().contains("unauthorized"), refused.output());
        stack.nucleus().assertWithoutToken(kind.name(), allowed.output());
        stack.assertPulled(kind, allowed, image);
        stack.nucleus().assertHidesToken(kind.name(), "v2/" + Nucleus.OCI_RESTRICTED,
                image.layerPath().replaceFirst("^v2/", ""));
    }

    /**
     * On a host that also has a restricted repository, {@code /v2/} asks for a login. Only docker's older store gives
     * up there.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void readsOpenImageBesideRestrictedOnes(final Kind kind) throws IOException, InterruptedException {
        final var image = stack.published(OciImage.of());
        final var reference = Registry.MIXED + "/" + Nucleus.OCI_OPEN + "/" + image.name() + ":" + OciImage.TAG;

        var last = stack.client(kind).pull(reference, Optional.empty());
        if (kind == Kind.DOCKER_OLDER) {
            assertRefused(kind, last, image);
            assertTrue(last.output().contains(NO_LOGIN), last.output());
            last = stack.client(kind).pull(reference, Optional.of(login(stack.nucleus().token())));
        }

        stack.assertPulled(kind, last, image);
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = "CONTAINERD", mode = EnumSource.Mode.EXCLUDE)
    void logsInWithTokenOnly(final Kind kind) throws IOException, InterruptedException {
        final var allowed = stack.client(kind).login(login(stack.nucleus().token()));
        final var madeUp = "nucleus_" + "0".repeat(64);
        final var refused = stack.client(kind).login(login(madeUp));

        stack.nucleus().assertWithoutToken(kind.name(), allowed.output());
        assertEquals(0, allowed.exitCode(), allowed.output());
        assertFalse(refused.output().contains(madeUp), kind.name() + ": the made-up token was found");
        // crane stores a login without asking the registry.
        assertTrue(kind == Kind.CRANE ? refused.exitCode() == 0 : refused.failed(), refused.output());
    }

    /** nucleus asks the token service once, for this image and to pull alone, with the login that only it gets. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void getsTheTokenThatTheUpstreamAsksFor(final Kind kind) throws IOException, InterruptedException {
        final var image = stack.published(OciImage.of());

        final var pull = stack.client(kind).pull(reference(Nucleus.oci(Behaviour.CHALLENGED), image), Optional.empty());

        stack.assertPulled(kind, pull, image);
        assertEquals(
                List.of("tokens:" + UpstreamServer.PORT + " /token?service=upstream&scope=repository%3A" + image.name()
                        + "%3Apull"),
                stack.upstream().requests().stream()
                        .filter(line -> line.contains("/token?") && line.contains(image.name())).toList());
        assertEquals(1, stack.upstream().asked(Behaviour.CHALLENGED, image.layerPath()), kind.name());
        final var log = stack.nucleus().logWith(image.layerPath().substring("v2/".length()));
        assertFalse(log.contains(stack.upstream().password()), "the login's password was found");
        assertFalse(log.contains(Nucleus.base64(UpstreamServer.USER + ":" + stack.upstream().password())),
                "the Basic login was found");
    }

    /**
     * The upstream holds the second half of the layer back until both clients have received some of the first. So the
     * two requests overlap, and nucleus has to answer both from one download.
     */
    @Test
    void downloadsOnceForTwoClientsAtOnce() throws IOException, InterruptedException, ExecutionException {
        final var image = stack.published(OciImage.of(LARGE));
        final var reference = reference(Nucleus.oci(Behaviour.HELD), image);
        final var both = List.of(Kind.CONTAINERD, Kind.PODMAN);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var pulls = both.stream()
                    .map(kind -> executor.submit(() -> stack.client(kind).pull(reference, Optional.empty()))).toList();
            final boolean overlapped;
            try {
                overlapped = receive(both);
            } finally {
                stack.upstream().release(image.layerPath());
            }
            for (final var kind : both) {
                final var pull = pulls.get(both.indexOf(kind)).get();
                assertTrue(overlapped, "one client received nothing\n" + pull.output());
                stack.assertPulled(kind, pull, image);
            }
        }
        assertEquals(1, stack.upstream().asked(Behaviour.HELD, image.layerPath()));
    }

    @Test
    void clientsHaveNoExtraRights() {
        stack.clients().forEach((kind, client) -> {
            final var host = client.container().getContainerInfo().getHostConfig();
            assertNotEquals(true, host.getPrivileged(), kind.name());
            assertEquals(0, Objects.requireNonNullElse(host.getCapAdd(), new Object[0]).length, kind.name());
            assertEquals(0, Objects.requireNonNullElse(host.getDevices(), new Object[0]).length, kind.name());
            assertEquals(List.of(), Objects.requireNonNullElse(host.getSecurityOpts(), List.of()), kind.name());
        });
    }

    private static Login login(final String password) {
        return new Login(Registry.MIXED, Nucleus.USER, password);
    }

    /** Returns the image's name by tag in a repository on {@link Registry#IMAGES}. */
    private static String reference(final String repository, final OciImage image) {
        return Registry.IMAGES + "/" + repository + "/" + image.name() + ":" + OciImage.TAG;
    }

    /** Waits, at most 30 seconds, until each of the clients receives a layer, and returns whether they did. */
    private static boolean receive(final List<Kind> kinds) throws IOException, InterruptedException {
        final var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        for (final var kind : kinds) {
            while (!stack.client(kind).receives()) {
                if (System.nanoTime() > deadline) {
                    return false;
                }
                Thread.sleep(Duration.ofMillis(100));
            }
        }
        return true;
    }

    /** Pulls an image by its tag and another by its digest. The upstream is asked for the layer of each once. */
    private static void assertPullsOnce(final Kind kind, final Supplier<OciImage> images)
            throws IOException, InterruptedException {
        for (final var byDigest : List.of(false, true)) {
            // An image of its own, so that what the first pull left cannot answer the second.
            final var image = stack.published(images.get());
            final var reference = Registry.IMAGES + "/" + Nucleus.oci(Behaviour.PLAIN) + "/" + image.name()
                    + (byDigest ? "@" + image.taggedDigest() : ":" + OciImage.TAG);

            stack.assertPulled(kind, stack.client(kind).pull(reference, Optional.empty()), image);
            // crane keeps nothing between pulls, so nucleus answers this one, from its store.
            stack.assertPulled(Kind.CRANE, stack.client(Kind.CRANE).pull(reference, Optional.empty()), image);

            assertEquals(1, stack.upstream().asked(Behaviour.PLAIN, image.layerPath()), kind.name() + " " + reference);
        }
    }

    private static void assertRefused(final Kind kind, final Execution pull, final OciImage image)
            throws IOException, InterruptedException {
        assertTrue(pull.failed(), pull.output());
        assertFalse(stack.client(kind).pulled(pull), pull.output());
        assertFalse(stack.client(kind).holds(pull, image), pull.output());
    }

    /**
     * A pull fails because nucleus cut off the layer, which it had begun with 200, also where the client asked again.
     * The event is how nucleus's line about the layer starts.
     */
    private static void assertCutOff(final Kind kind, final OciImage made, final Behaviour behaviour,
            final String event) throws IOException, InterruptedException {
        final var image = stack.published(made);
        final var repository = Nucleus.oci(behaviour);

        final var pull = stack.client(kind).pull(reference(repository, image), Optional.empty());

        assertRefused(kind, pull, image);
        // What docker's older store prints when it asks for the rest of a layer and gets all of it.
        assertTrue(pull.output().contains("unexpected EOF")
                || pull.output().contains("expected HTTP 206 from byte range request"), pull.output());
        final var path = image.layerPath().substring("v2/".length());
        stack.nucleus().assertCutOff(kind.name(), repository, URI.create("/v2/" + repository + "/" + path), path,
                event);
    }
}
