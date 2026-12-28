package de.vptr.nucleus.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.containers.Network;

import de.vptr.nucleus.e2e.ImageClient.Kind;
import de.vptr.nucleus.e2e.ImageClient.Login;

/**
 * Container clients that are set up with nucleus in the place of a registry, by the image names of that registry. The
 * upstream stands in for the registry as well, so a client that goes past nucleus gets the image there, and its
 * requests are recorded. These tests say what a client does after a refusal, not what it should do:
 * {@code docs/operations.md} tells operators which set-up keeps an image out.
 */
class OciMirrorIT {

    private static final String DOCKER_HUB = "registry-1.docker.io";

    /** The registry of the images that containerd and podman ask for. */
    private static final String ELSEWHERE = "elsewhere:" + UpstreamServer.PORT;

    private static final String DENIED = Registry.IMAGES + "/" + Nucleus.OCI_DENIED;

    private static final String RESTRICTED = Registry.MIXED + "/" + Nucleus.OCI_RESTRICTED;

    /** The set-ups. The Docker daemon has its mirrors in its own options, so each needs one of its own. */
    enum SetUp {

        DOCKER(Kind.DOCKER, Registry.MIRROR), DOCKER_OLDER(Kind.DOCKER_OLDER, Registry.MIRROR),
        DOCKER_RESTRICTED(Kind.DOCKER, Registry.MIRROR_RESTRICTED),
        DOCKER_OLDER_RESTRICTED(Kind.DOCKER_OLDER, Registry.MIRROR_RESTRICTED), CONTAINERD(Kind.CONTAINERD, ""),
        PODMAN(Kind.PODMAN, "");

        private final Kind kind;
        private final String mirror;

        SetUp(final Kind kind, final String mirror) {
            this.kind = kind;
            this.mirror = mirror;
        }

        private ImageClient client(final Network network, final String certificates) {
            return this.mirror.isEmpty() ? new ImageClient(network, this.kind, certificates)
                    : new ImageClient(network, this.kind, certificates, "--registry-mirror=https://" + this.mirror);
        }
    }

    private static ImageStack<SetUp> stack;

    @BeforeAll
    static void start() throws IOException, InterruptedException, ExecutionException {
        stack = ImageStack.start(List.of(SetUp.values()),
                (network, setUp, certificates) -> setUp.client(network, certificates));
    }

    /**
     * Without the right to unpack, the older store takes its own failure for one of the mirror and goes on to Docker
     * Hub. So only the other can show that a good mirror is the only one asked.
     */
    @ParameterizedTest
    @EnumSource(value = SetUp.class, names = { "DOCKER", "DOCKER_OLDER" })
    void dockerPullsImagesOfDockerHubThroughItsMirror(final SetUp setUp) throws IOException, InterruptedException {
        final var image = published("library");

        final var pull = stack.client(setUp).pull(hubName(image), Optional.empty());

        stack.assertPulled(setUp, pull, image);
        assertEquals(1, stack.upstream().asked(Behaviour.PLAIN, image.layerPath()), pull.output());
        assertEquals(setUp == SetUp.DOCKER_OLDER, asked(DOCKER_HUB, image), pull.output());
    }

    /** nucleus denies the image, and docker gets it from Docker Hub, without a word. */
    @ParameterizedTest
    @EnumSource(value = SetUp.class, names = { "DOCKER", "DOCKER_OLDER" })
    void dockerGoesPastItsMirrorAfterDenial(final SetUp setUp) throws IOException, InterruptedException {
        final var image = published("library/denied");

        final var pull = stack.client(setUp).pull(hubName(image), Optional.empty());

        stack.assertPulled(setUp, pull, image);
        assertAnswered("", image, 403);
        assertTrue(asked(DOCKER_HUB, image), pull.output());
    }

    /**
     * A mirror that needs a token refuses docker, which goes on to Docker Hub. Only the older store sends the mirror
     * the login for Docker Hub, which nucleus refuses and does not log.
     */
    @ParameterizedTest
    @EnumSource(value = SetUp.class, names = { "DOCKER_RESTRICTED", "DOCKER_OLDER_RESTRICTED" })
    void dockerGoesPastMirrorThatNeedsToken(final SetUp setUp) throws IOException, InterruptedException {
        final var image = published("library");
        final var user = "hub-" + UUID.randomUUID();
        final var password = UUID.randomUUID().toString();
        final var refusal = "Refused a request for " + Nucleus.MIRROR_RESTRICTED + " from ";
        final var before = stack.nucleus().logLines(refusal, 0);

        final var pull = stack.client(setUp).pull(hubName(image), Optional.of(hubLogin(user, password)));

        stack.assertPulled(setUp, pull, image);
        assertTrue(asked(DOCKER_HUB, image), pull.output());
        final var log = stack.nucleus().logWith(refusal);
        assertEquals(setUp.kind == Kind.DOCKER_OLDER, stack.nucleus().logLines(refusal, 0) > before, pull.output());
        assertFalse(log.contains(user) || log.contains(password) || log.contains(Nucleus.base64(user + ":" + password)),
                "the login for Docker Hub was found");
    }

    /** With a token in the place of the login for Docker Hub, the older store reads the mirror, the other does not. */
    @ParameterizedTest
    @EnumSource(value = SetUp.class, names = { "DOCKER_RESTRICTED", "DOCKER_OLDER_RESTRICTED" })
    void onlyTheOlderStoreSendsItsMirrorTheToken(final SetUp setUp) throws IOException, InterruptedException {
        final var image = published("library");

        final var pull =
                stack.client(setUp).pull(hubName(image), Optional.of(hubLogin(Nucleus.USER, stack.nucleus().token())));

        stack.assertPulled(setUp, pull, image);
        assertEquals(setUp.kind == Kind.DOCKER_OLDER ? 1 : 0,
                stack.upstream().asked(Behaviour.PLAIN, image.layerPath()), pull.output());
        stack.nucleus().assertWithoutToken(setUp.name(), stack.nucleus().log());
    }

    /** nucleus as a mirror before the registry: after a denial and without a login the client goes on to it. */
    @ParameterizedTest
    @EnumSource(value = SetUp.class, names = { "CONTAINERD", "PODMAN" })
    void goesPastMirrorAfterRefusal(final SetUp setUp) throws IOException, InterruptedException {
        for (final var refusing : Map.of(DENIED, 403, RESTRICTED, 401).entrySet()) {
            final var image = published("denied");
            stack.client(setUp).configure(ELSEWHERE, setUp == SetUp.CONTAINERD ? """
                    server = "https://%s"
                    [host."https://%s"]
                      override_path = true
                    """.formatted(ELSEWHERE, apiOf(refusing.getKey())) : """
                    [[registry]]
                    prefix = "%1$s"
                    location = "%1$s"
                    [[registry.mirror]]
                    location = "%2$s"
                    """.formatted(ELSEWHERE, refusing.getKey()));

            final var pull = stack.client(setUp).pull(elsewhereName(image), Optional.empty());

            stack.assertPulled(setUp, pull, image);
            assertAnswered(refusing.getKey().substring(refusing.getKey().indexOf('/') + 1) + "/", image,
                    refusing.getValue());
            assertTrue(asked(ELSEWHERE, image), pull.output());
        }
    }

    /** nucleus in the place of the registry, as the documentation tells: a denied image stays out. */
    @ParameterizedTest
    @EnumSource(value = SetUp.class, names = { "CONTAINERD", "PODMAN" })
    void staysWithNucleusInPlaceOfTheRegistry(final SetUp setUp) throws IOException, InterruptedException {
        final var denied = published("denied");
        final var allowed = published("allowed");
        stack.client(setUp).configure(ELSEWHERE, setUp == SetUp.CONTAINERD ? """
                server = "https://%s"
                override_path = true
                """.formatted(apiOf(DENIED)) : """
                [[registry]]
                prefix = "%s"
                location = "%s"
                """.formatted(ELSEWHERE, DENIED));

        final var refused = stack.client(setUp).pull(elsewhereName(denied), Optional.empty());
        final var pull = stack.client(setUp).pull(elsewhereName(allowed), Optional.empty());

        assertNotEquals(0, refused.exitCode(), refused.output());
        assertFalse(stack.client(setUp).holds(refused, denied), refused.output());
        assertAnswered(Nucleus.OCI_DENIED + "/", denied, 403);
        stack.assertPulled(setUp, pull, allowed);
        assertFalse(asked(ELSEWHERE, denied) || asked(ELSEWHERE, allowed), pull.output());
    }

    private static OciImage published(final String segment) {
        return stack.published(OciImage.below(segment));
    }

    private static String hubName(final OciImage image) {
        return image.name().replaceFirst("^library/(?!denied/)", "") + ":" + OciImage.TAG;
    }

    private static Login hubLogin(final String user, final String password) {
        return new Login("https://index.docker.io/v1/", user, password);
    }

    private static String elsewhereName(final OciImage image) {
        return ELSEWHERE + "/" + image.name() + ":" + OciImage.TAG;
    }

    /** Returns where the API of a repository begins, given its host and path. */
    private static String apiOf(final String repository) {
        return repository.replaceFirst("/", "/v2/");
    }

    /** Returns whether a client asked this registry itself for the image. */
    private static boolean asked(final String registry, final OciImage image) {
        return stack.upstream().requests().stream()
                .anyMatch(line -> line.startsWith(registry + " /v2/" + image.name() + "/"));
    }

    /** Asserts that nucleus was asked for the image by its tag, and answered with this status alone. */
    private static void assertAnswered(final String path, final OciImage image, final int status)
            throws InterruptedException {
        final var request = " /v2/" + path + image.name() + "/manifests/" + OciImage.TAG;
        final var lines = stack.nucleus().logWith(request).lines().filter(line -> line.contains(request)).toList();
        assertFalse(lines.isEmpty(), request);
        assertTrue(lines.stream().allMatch(line -> line.contains(" HTTP/1.1\" " + status + " ")), lines.toString());
    }
}
