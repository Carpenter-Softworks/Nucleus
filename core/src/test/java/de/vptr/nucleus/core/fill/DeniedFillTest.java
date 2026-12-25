package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static de.vptr.nucleus.core.fill.Stored.GONE;
import static de.vptr.nucleus.core.fill.Stored.INDEX;
import static de.vptr.nucleus.core.fill.Stored.KEPT;
import static de.vptr.nucleus.core.fill.Stored.NEW;
import static de.vptr.nucleus.core.fill.Stored.OLD;
import static de.vptr.nucleus.core.fill.Stored.STALE;
import static de.vptr.nucleus.core.fill.Stored.UNREACHABLE;
import static de.vptr.nucleus.core.fill.Stored.UNUSED;
import static de.vptr.nucleus.core.fill.Stored.assertRefused;
import static de.vptr.nucleus.core.fill.Stored.assertServed;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.DeniedException;
import de.vptr.nucleus.core.store.DenyRules;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

/** What requests get for content that a deny rule names, which is never a stored copy of it. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DeniedFillTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final byte[] LARGE = Contents.ofLength(2 * HOLD_BACK + 1000);
    /** Short enough to be described only once verified. */
    private static final byte[] SMALL = Contents.ofLength(500);

    @TempDir
    private Path root;

    private static DenyRules denying(final byte[] content) {
        return new DenyRules(Set.of(Contents.sha256(content)), Map.of());
    }

    private static Stream<Boolean> methods() {
        return Stream.of(false, true);
    }

    /** A cache that holds the old content, stale or older, and has a rule against it since a restart. */
    private TestCache denied(final Duration age) throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, INDEX, age);
        return cache.restartedWith(denying(OLD));
    }

    private static CacheEntry entry(final TestCache cache) throws IOException {
        return cache.index().find(INDEX.key()).orElseThrow();
    }

    /** Finds the denial, which a request of a shared fill has one step further down, and checks its rule. */
    private static DeniedException assertDenial(final Throwable failure, final String rule) {
        final var denial = Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
                .filter(DeniedException.class::isInstance).map(DeniedException.class::cast).findFirst().orElseThrow();
        assertEquals(rule, denial.rule());
        return denial;
    }

    private static DeniedException assertDenial(final Throwable failure, final byte[] content) {
        return assertDenial(failure, Contents.sha256(content).toString());
    }

    /** The listener heard of one failure, with this rule, and of nothing else. */
    private static void assertTold(final TestCache cache, final byte[] content) {
        assertEquals(1, cache.failures().size());
        final var failure = assertInstanceOf(FillException.class, cache.failures().getFirst());
        assertEquals(Reason.DENIED, failure.reason());
        assertDenial(failure, content);
        assertEquals(List.of(), cache.stale());
        assertEquals(List.of(), cache.removals());
    }

    /** Nobody announces the digest, so the content arrives, and all but its end is read. */
    @Test
    void requestsJoinedToLargeDeniedFillGetNoneOfItsEnd() throws Exception {
        final var cache = new TestCache(this.root).restartedWith(denying(LARGE));
        final var upstream = new FedUpstream(OptionalLong.of(LARGE.length));
        final var requests = Stream.generate(() -> cache.request(upstream)).limit(3).toList();
        TestCache.await(() -> cache.fills().pendingRequests() == 3);
        upstream.send(LARGE);
        cache.awaitParked(3);
        upstream.end();
        for (final var request : requests) {
            final var failure = request.failure(FillException.class);
            assertEquals(Reason.DENIED, failure.reason());
            assertArrayEquals(Arrays.copyOf(LARGE, LARGE.length - HOLD_BACK), request.received());
        }
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.filesIn(""));
        assertEquals(Optional.empty(), cache.index().find(TestCache.JAR.key()));
        assertEquals(1, upstream.fetches());
        assertEquals(1, cache.failures().size());
        final var failure = assertInstanceOf(FillException.class, cache.failures().getFirst());
        assertEquals(Reason.DENIED, failure.reason());
        assertDenial(failure, LARGE);
    }

    @ParameterizedTest
    @MethodSource("methods")
    void advertisedDigestIsRefusedBeforeAnythingIsRead(final boolean head) throws Exception {
        final var cache = new TestCache(this.root).restartedWith(denying(LARGE));
        final var upstream = new FedUpstream(LARGE);
        upstream.feedAhead((buffer, offset) -> {
            throw new IOException("the body was read");
        });
        assertDenial(assertRefused(cache, TestCache.JAR, upstream, head, Reason.DENIED), LARGE);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.filesIn(""));
        assertTold(cache, LARGE);
    }

    @ParameterizedTest
    @MethodSource("methods")
    void deniedPathIsNeitherFetchedNorServed(final boolean head) throws Exception {
        final var open = new TestCache(this.root);
        Stored.store(open, INDEX, Duration.ZERO);
        final var cache = open.restartedWith(
                new DenyRules(Set.of(), Map.of("releases", Set.of(TestCache.JAR.key().path(), INDEX.key().path()))));
        for (final var resource : List.of(TestCache.JAR, INDEX)) {
            final var failure = assertRefused(cache, resource, UNUSED, head, Reason.DENIED);
            assertDenial(failure, resource.key().path());
        }
        cache.assertNothingLeft();
        assertEquals(2, cache.failures().size());
    }

    @ParameterizedTest
    @MethodSource("methods")
    void storedDeniedContentThatNeverChangesIsNotFetchedAgain(final boolean head) throws Exception {
        final var open = new TestCache(this.root);
        Stored.store(open, TestCache.JAR, Duration.ZERO);
        final var cache = open.restartedWith(denying(OLD));
        assertDenial(assertRefused(cache, TestCache.JAR, UNUSED, head, Reason.DENIED), OLD);
        cache.assertNothingLeft();
        assertTold(cache, OLD);
    }

    @ParameterizedTest
    @MethodSource("methods")
    void contentThatTheUpstreamReplacedIsServed(final boolean head) throws Exception {
        final var cache = this.denied(STALE);
        assertServed(cache, INDEX, Contents.sending(SMALL, SMALL), head, SMALL);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.failures());
    }

    private static Stream<Arguments> passingFailures() {
        return Stream.of(StaleFillTest.Passing.values())
                .flatMap(failing -> Stream.of(STALE, Stored.EXPIRED).map(age -> Arguments.of(failing, age)));
    }

    /** New content is passed on as it arrives, since no copy can take its place. */
    @ParameterizedTest
    @MethodSource("passingFailures")
    void passingFailureNeverGivesTheDeniedCopy(final StaleFillTest.Passing failing, final Duration age)
            throws Exception {
        final var cache = this.denied(age);
        final var entry = entry(cache);
        final var request = cache.request(INDEX, failing.source());
        final var failure = request.failure(FillException.class);
        assertEquals(Reason.DENIED, failure.reason(), failure::toString);
        assertArrayEquals(Arrays.copyOf(NEW, request.received().length), request.received());
        cache.assertNothingLeft();
        assertTold(cache, OLD);
        // With why no new content took the copy's place.
        final var told = Objects.requireNonNull(cache.failures().getFirst().getCause());
        assertNotNull(told.getCause());
        assertEquals(entry, entry(cache));
    }

    @Test
    void headOfDeniedCopyHearsOfTheOutage() throws Exception {
        final var cache = this.denied(STALE);
        assertDenial(assertRefused(cache, INDEX, UNREACHABLE, true, Reason.DENIED), OLD);
        cache.assertNothingLeft();
        assertTold(cache, OLD);
    }

    /** As {@link StaleFillTest#noPlaceForTheFillGivesTheStoredCopy}, where there is no copy to give. */
    @ParameterizedTest
    @MethodSource("methods")
    void noPlaceForTheRefreshNeverGivesTheDeniedCopy(final boolean head) throws Exception {
        final var open = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
        Stored.store(open, INDEX, STALE);
        final var cache = open.restartedWith(denying(OLD));
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(holder);
        holder.send(NEW, 0, 1);
        assertDenial(assertRefused(cache, INDEX, UNUSED, head, Reason.DENIED), OLD);
        holder.send(NEW, 1, NEW.length);
        holder.end();
        assertArrayEquals(NEW, holding.body());
        cache.assertNothingLeft();
        assertTold(cache, OLD);
    }

    private static Stream<ContentSource> lastingFailures() {
        return Stream.of(() -> {
            throw new IOException("upstream.example: 401");
        }, Contents.sending(Contents.corrupted(NEW), NEW));
    }

    @ParameterizedTest
    @MethodSource("lastingFailures")
    void lastingFailureStaysThatFailure(final ContentSource source) throws Exception {
        final var cache = this.denied(STALE);
        final var request = cache.request(INDEX, source);
        assertEquals(Reason.FAILED, request.failure(FillException.class).reason());
        cache.assertNothingLeft();
        assertEquals(1, cache.failures().size());
    }

    /** The old content is fine here, and could stand in if the new one were not refused. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void deniedNewContentIsNotMadeUpForByTheStaleCopy(final boolean advertised) throws Exception {
        final var open = new TestCache(this.root);
        Stored.store(open, INDEX, STALE);
        final var cache = open.restartedWith(denying(NEW));
        final var entry = entry(cache);
        final var upstream = advertised ? new FedUpstream(NEW) : new FedUpstream(OptionalLong.of(NEW.length));
        final var request = cache.request(INDEX, upstream);
        if (!advertised) {
            upstream.send(NEW);
            upstream.end();
        }
        assertEquals(Reason.DENIED, request.failure(FillException.class).reason());
        assertEquals(0, request.received().length);
        cache.assertNothingLeft();
        assertTold(cache, NEW);
        assertEquals(entry, entry(cache));
        assertServed(cache, INDEX, UNREACHABLE, false, OLD);
    }

    /** What replaced the copy while the refresh ran has a rule against it, which the store would not have let in. */
    @Test
    void deniedContentFoundAfterTheFailureDoesNotStandIn() throws Exception {
        final var open = new TestCache(this.root);
        Stored.store(open, INDEX, STALE);
        final var elsewhere = TestCache.resource("elsewhere");
        assertServed(open, elsewhere, Contents.sending(SMALL, SMALL), false, SMALL);
        open.awaitFillsOver();
        final var replacing = open.index().find(elsewhere.key()).orElseThrow();
        final var cache = open.restartedWith(denying(SMALL));
        final var failure = assertRefused(cache, INDEX, () -> {
            cache.index().publish(INDEX.key(), replacing);
            return UNREACHABLE.fetch();
        }, false, Reason.FAILED);
        assertInstanceOf(UpstreamUnavailableException.class, failure.getCause());
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.stale());
    }

    @ParameterizedTest
    @MethodSource("methods")
    void removedDeniedContentThatIsKeptIsRefused(final boolean head) throws Exception {
        final var open = new TestCache(this.root);
        Stored.store(open, KEPT, STALE);
        final var cache = open.restartedWith(denying(OLD));
        assertDenial(assertRefused(cache, KEPT, GONE, head, Reason.DENIED), OLD);
        cache.assertNothingLeft();
        assertTold(cache, OLD);
        // The answer is remembered, so nobody is asked.
        assertDenial(assertRefused(cache, KEPT, UNUSED, head, Reason.DENIED), OLD);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.removals());
        assertTrue(cache.index().find(KEPT.key()).isPresent());
        cache.passTime(MINUTE);
        assertServed(cache, KEPT, Contents.sending(SMALL, SMALL), head, SMALL);
    }

    @ParameterizedTest
    @MethodSource("methods")
    void removedDeniedContentIsDroppedAsAnyOther(final boolean head) throws Exception {
        final var cache = this.denied(STALE);
        assertRefused(cache, INDEX, GONE, head, Reason.NOT_FOUND);
        cache.assertNothingLeft();
        assertEquals(Optional.empty(), cache.index().find(INDEX.key()));
        assertEquals(1, cache.removals().size());
        assertFalse(cache.removals().getFirst().kept());
        assertEquals(List.of(), cache.failures());
    }

    @Test
    void refusalIsNotRememberedAsMissing() throws Exception {
        final var cache = new TestCache(this.root).restartedWith(denying(OLD));
        assertRefused(cache, INDEX, Contents.sending(OLD, OLD), false, Reason.DENIED);
        cache.awaitFillsOver();
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
    }

    /** An answer of the upstream is what ends a pause, also one whose content is then refused. */
    @Test
    void refusedAdvertisedDigestEndsThePause() throws Exception {
        final var open = new TestCache(this.root);
        Stored.store(open, INDEX, STALE);
        final var cache = open.restartedWith(denying(LARGE));
        assertServed(cache, INDEX, UNREACHABLE, false, OLD);
        cache.awaitFillsOver();
        assertServed(cache, INDEX, UNUSED, false, OLD);
        assertRefused(cache, TestCache.resource("other"), Contents.sending(LARGE, LARGE), false, Reason.DENIED);
        cache.awaitFillsOver();
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        cache.assertNothingLeft();
    }

    /** A denied copy has nothing to fall back to, so its failures begin no pause and it asks during one. */
    @Test
    void deniedCopyAsksDuringPauseAndBeginsNone() throws Exception {
        final var open = new TestCache(this.root);
        final var other = TestCache.resource("other", INDEX.freshness().orElseThrow());
        Stored.store(open, INDEX, STALE);
        assertServed(open, other, Contents.sending(SMALL, SMALL), false, SMALL);
        open.awaitFillsOver();
        open.index().age(other.key(), STALE);
        final var cache = open.restartedWith(denying(OLD));
        assertRefused(cache, INDEX, UNREACHABLE, false, Reason.DENIED);
        cache.awaitFillsOver();
        // Asked, so no pause began.
        assertRefused(cache, other, () -> {
            throw new IOException("upstream.example: 401");
        }, false, Reason.FAILED);
        cache.awaitFillsOver();
        assertServed(cache, other, UNREACHABLE, false, SMALL);
        cache.awaitFillsOver();
        assertServed(cache, INDEX, Contents.sending(SMALL, SMALL), false, SMALL);
        cache.assertNothingLeft();
    }
}
