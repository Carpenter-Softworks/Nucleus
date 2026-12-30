package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Contents.HOLD_BACK;
import static de.vptr.nucleus.core.fill.Stored.INDEX;
import static de.vptr.nucleus.core.fill.Stored.NEW;
import static de.vptr.nucleus.core.fill.Stored.OLD;
import static de.vptr.nucleus.core.fill.Stored.REFUSED;
import static de.vptr.nucleus.core.fill.Stored.STALE;
import static de.vptr.nucleus.core.fill.Stored.UNREACHABLE;
import static de.vptr.nucleus.core.fill.Stored.UNUSED;
import static de.vptr.nucleus.core.fill.Stored.assertRefused;
import static de.vptr.nucleus.core.fill.Stored.assertServed;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.config.Downloads;
import de.vptr.nucleus.core.config.Upstream;
import de.vptr.nucleus.core.digest.RefusedContentException;
import de.vptr.nucleus.core.digest.Verification;
import de.vptr.nucleus.core.fill.FillException.Reason;
import de.vptr.nucleus.core.parse.Parsers;
import de.vptr.nucleus.core.parse.RefusedDocumentException;
import de.vptr.nucleus.core.store.BlobStore;
import de.vptr.nucleus.core.store.CacheEntry;
import de.vptr.nucleus.core.store.InMemoryCacheIndex;
import de.vptr.nucleus.core.store.Resource;
import de.vptr.nucleus.core.store.StoreLimits;
import de.vptr.nucleus.core.upstream.BrokenBodyException;
import de.vptr.nucleus.core.upstream.FetchDeniedException;
import de.vptr.nucleus.core.upstream.UpstreamClient;
import de.vptr.nucleus.core.upstream.UpstreamUnavailableException;

/** Which failures of a refresh lead to the stored copy, for a GET and for a HEAD. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StaleFillTest {

    @TempDir
    private Path root;

    /** A way to fail that the stored copy makes up for. */
    enum Passing {
        UNREACHABLE_UPSTREAM, UNREACHABLE_BODY, BROKEN_BODY, CUT_OFF, NOT_FOUND_AT_FALLBACK;

        ContentSource source() {
            return switch (this) {
                case UNREACHABLE_UPSTREAM -> Stored.UNREACHABLE;
                case UNREACHABLE_BODY -> Stored.breaking(new UpstreamUnavailableException("upstream.example: reset"));
                case BROKEN_BODY -> Stored.breaking(new BrokenBodyException("upstream.example: stalled"));
                case CUT_OFF -> Stored.cutOff();
                case NOT_FOUND_AT_FALLBACK -> () -> {
                    throw FillException.notFoundAtFallback("mirror.example: 404");
                };
            };
        }
    }

    /** A way to fail that the client has to hear of. */
    enum Lasting {
        UNAUTHORIZED, WRAPPED_REFUSAL, REFUSED_URL, UNREADABLE_INDEX, DEFECT, FAILED_FILL;

        ContentSource source(final TestCache cache) throws GeneralSecurityException, IOException {
            return switch (this) {
                case UNAUTHORIZED -> () -> {
                    throw new IOException("upstream.example: 401");
                };
                // Only the type of the exception itself counts, as for an answer of a token service.
                case WRAPPED_REFUSAL -> () -> {
                    throw new IOException("auth.example: an answer that cannot be read",
                            new RefusedContentException("auth.example: a body larger than allowed"));
                };
                case REFUSED_URL -> {
                    final var refusal = denied();
                    yield () -> {
                        throw refusal;
                    };
                }
                case UNREADABLE_INDEX -> {
                    // After the request's own search, so that the fill's fails.
                    cache.index().afterNextFind(() -> cache.index().afterNextFind(() -> {
                        throw new IOException("The index is gone");
                    }));
                    yield UNUSED;
                }
                case DEFECT -> () -> {
                    throw new IllegalStateException("bug");
                };
                case FAILED_FILL -> () -> {
                    throw new FillException(Reason.FAILED, "inner", new IOException("inner"));
                };
            };
        }

        /** Only the client can make this exception, so it is asked for a URL that it refuses before connecting. */
        private static IOException denied() throws GeneralSecurityException, IOException {
            final var upstream = new Upstream(URI.create("https://upstream.example/"), Optional.empty(), Set.of(),
                    Set.of(), List.of(), List.of(), "upstream.example");
            try (var client = new UpstreamClient(upstream, (host, cause) -> {
            }, Duration.ofMinutes(1))) {
                return assertThrows(FetchDeniedException.class,
                        () -> client.get(URI.create("http://upstream.example/"), "*/*", 1));
            }
        }
    }

    /** What an upstream sent with a 200 that is not served, which the stored copy makes up for. */
    enum Refused {
        DOCUMENT_IN_FETCH, DOCUMENT_IN_BODY, WRONG_DIGEST, NO_DIGEST, OVER_QUOTA, MORE_THAN_DECLARED, NEGATIVE_LENGTH,
        THROWN_IN_FETCH;

        /** The same entry for all, of which one demands a digest. */
        Resource resource() {
            return this == NO_DIGEST ? new Resource(INDEX.key(), INDEX.freshness(), Verification.VERIFIED) : INDEX;
        }

        /** A cache with this copy, and for one of them without room for the new content. */
        TestCache cache(final Path root, final Duration age) throws Exception {
            final var room = this == OVER_QUOTA ? new StoreLimits(10_000, Map.of(), 0) : TestCache.ROOMY;
            final var cache = new TestCache(root, TestCache.limits(9, 99, 99, Long.MAX_VALUE), room);
            Stored.store(cache, this.resource(), age);
            return cache;
        }

        ContentSource source() {
            return switch (this) {
                case DOCUMENT_IN_FETCH -> {
                    final var refusal = refusedDocument();
                    yield () -> {
                        throw refusal;
                    };
                }
                case DOCUMENT_IN_BODY -> Stored.breaking(refusedDocument());
                case WRONG_DIGEST -> Contents.sending(Contents.corrupted(NEW), NEW);
                case NO_DIGEST -> declaring(NEW.length);
                case OVER_QUOTA -> Contents.sending(NEW, NEW);
                case MORE_THAN_DECLARED -> declaring(NEW.length - 1);
                case NEGATIVE_LENGTH -> declaring(-1);
                case THROWN_IN_FETCH -> REFUSED;
            };
        }

        /** Only the parsers can make this exception. */
        private static RefusedDocumentException refusedDocument() {
            return assertThrows(RefusedDocumentException.class,
                    () -> Parsers.xml("<!DOCTYPE a><a/>".getBytes(UTF_8), _ -> ""));
        }

        /** The new content without a digest, as this many bytes. */
        private static ContentSource declaring(final long length) {
            return () -> new UpstreamResponse(new ByteArrayInputStream(NEW), OptionalLong.of(length), Optional.empty(),
                    Set.of());
        }
    }

    /** The same content and declarations, as a later mirror sends them. */
    private static ContentSource fromLaterMirror(final ContentSource source) {
        return () -> {
            final var response = source.fetch();
            return new UpstreamResponse(response.body(), response.length(), response.contentType(),
                    response.advertised(), Optional.of("mirror.example"));
        };
    }

    private static Stream<Boolean> methods() {
        return Stream.of(false, true);
    }

    private TestCache cache() throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, INDEX, STALE);
        return cache;
    }

    private static CacheEntry entry(final TestCache cache) throws IOException {
        return cache.index().find(INDEX.key()).orElseThrow();
    }

    /** The copy stands in, and the listener hears when it was fetched. */
    private static void assertStoodIn(final TestCache cache, final CacheEntry entry) throws IOException {
        cache.assertNothingLeft();
        assertEquals(entry, entry(cache));
        assertEquals(1, cache.stale().size());
        assertEquals(INDEX.key(), cache.stale().getFirst().key());
        assertEquals(entry.fetchedAt(), cache.stale().getFirst().fetchedAt());
        assertEquals(List.of(), cache.failures());
        assertEquals(List.of(), cache.removals());
    }

    private static Stream<Arguments> passingFailures() {
        return methods().flatMap(head -> Stream.of(Passing.values()).map(failing -> Arguments.of(failing, head)));
    }

    @ParameterizedTest
    @MethodSource("passingFailures")
    void passingFailureGivesTheStoredCopy(final Passing failing, final boolean head) throws Exception {
        final var cache = this.cache();
        final var entry = entry(cache);
        assertServed(cache, INDEX, failing.source(), head, OLD);
        assertStoodIn(cache, entry);
    }

    @ParameterizedTest
    @EnumSource(Passing.class)
    void expiredCopyDoesNotStandIn(final Passing failing) throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, INDEX, Stored.EXPIRED);
        final var reason = failing == Passing.NOT_FOUND_AT_FALLBACK ? Reason.NOT_FOUND : Reason.FAILED;
        // Not assertRefused: without a stale copy, content can be passed on as it arrives.
        assertEquals(reason, cache.request(INDEX, failing.source()).failure(FillException.class).reason());
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.stale());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void copyThatExpiresWhileTheRefreshRunsDoesNotStandIn(final boolean head) throws Exception {
        final var cache = this.cache();
        assertRefused(cache, INDEX, () -> {
            cache.index().age(INDEX.key(), Stored.EXPIRED);
            return Stored.UNREACHABLE.fetch();
        }, head, Reason.FAILED);
        cache.assertNothingLeft();
        assertEquals(1, cache.failures().size());
        assertEquals(List.of(), cache.stale());
    }

    private static Stream<Arguments> refusals() {
        return methods().flatMap(head -> Stream.of(Refused.values()).map(refused -> Arguments.of(refused, head)));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    void refusedContentGivesTheStoredCopy(final Refused refused, final boolean head) throws Exception {
        final var cache = refused.cache(this.root, STALE);
        final var entry = entry(cache);
        assertServed(cache, refused.resource(), refused.source(), head, OLD);
        assertStoodIn(cache, entry);
        assertInstanceOf(RefusedContentException.class, cache.stale().getFirst().cause());
    }

    @ParameterizedTest
    @EnumSource(Refused.class)
    void expiredCopyDoesNotStandInForRefusedContent(final Refused refused) throws Exception {
        final var cache = refused.cache(this.root, Stored.EXPIRED);
        final var failure = cache.request(refused.resource(), refused.source()).failure(FillException.class);
        assertEquals(Reason.FAILED, failure.reason());
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.stale());
    }

    /** The store has room for the copy or the new content, but not for both. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void copyEvictedForTheNewContentDoesNotStandIn(final boolean head) throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(9, 99, 99, Long.MAX_VALUE),
                new StoreLimits(NEW.length + 500, Map.of(), 0));
        Stored.store(cache, INDEX, STALE);
        final var failure = assertRefused(cache, INDEX, Stored.cutOff(), head, Reason.FAILED);
        assertInstanceOf(BrokenBodyException.class, failure.getCause());
        cache.assertNothingLeft();
        assertEquals(Optional.empty(), cache.index().find(INDEX.key()));
        assertEquals(List.of(), cache.filesIn("blobs"));
        assertEquals(1, cache.failures().size());
        assertEquals(List.of(), cache.stale());
    }

    private static Stream<Arguments> lastingFailures() {
        return methods().flatMap(head -> Stream.of(Lasting.values()).map(failing -> Arguments.of(failing, head)));
    }

    @ParameterizedTest
    @MethodSource("lastingFailures")
    void lastingFailureReachesTheClient(final Lasting failing, final boolean head) throws Exception {
        final var cache = this.cache();
        final var entry = entry(cache);
        assertRefused(cache, INDEX, failing.source(cache), head, Reason.FAILED);
        cache.assertNothingLeft();
        assertEquals(entry, entry(cache));
        assertEquals(1, cache.failures().size());
        assertEquals(List.of(), cache.stale());
        assertEquals(List.of(), cache.removals());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void noPlaceForTheFillGivesTheStoredCopy(final boolean head) throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(1, 9, 9, Long.MAX_VALUE));
        Stored.store(cache, INDEX, STALE);
        final var entry = entry(cache);
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(holder);
        holder.send(NEW, 0, 1);
        assertServed(cache, INDEX, UNUSED, head, OLD);
        assertEquals(Reason.BUSY, ((FillException) cache.stale().getFirst().cause()).reason());
        holder.send(NEW, 1, NEW.length);
        holder.end();
        assertArrayEquals(NEW, holding.body());
        assertStoodIn(cache, entry);
    }

    /** A running download has all but 500 bytes of the quota promised, so the refresh finds no room. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void noRoomInTheStoreGivesTheStoredCopy(final boolean head) throws Exception {
        final var quota = 4 * HOLD_BACK;
        final var cache = new TestCache(this.root, TestCache.limits(9, 99, 99, Long.MAX_VALUE),
                new StoreLimits(quota, Map.of(), 0));
        Stored.store(cache, INDEX, STALE);
        final var holder = new FedUpstream(OptionalLong.of(quota - 500));
        final var holding = cache.request(holder);
        holder.send(NEW, 0, 1);
        assertServed(cache, INDEX, Contents.sending(OLD, OLD), head, OLD);
        assertEquals(Reason.BUSY, ((FillException) cache.stale().getFirst().cause()).reason());
        holder.feed((buffer, offset) -> {
            throw new IOException("Enough");
        });
        holding.failure(FillException.class);
        cache.assertNothingLeft();
        assertEquals(1, cache.stale().size());
    }

    /** The content that arrives too late is as much as was declared. */
    @Test
    void overdueRefreshGivesTheStoredCopy() throws Exception {
        final var cache = this.cache();
        final var upstream = new FedUpstream(NEW);
        final var request = cache.request(INDEX, upstream);
        upstream.send(NEW, 0, 1);
        cache.passTime(Duration.ofHours(1).plusNanos(1));
        upstream.feed(FedUpstream.part(NEW, 1, 2));
        assertArrayEquals(OLD, request.body());
        cache.assertNothingLeft();
        assertSame(BrokenBodyException.class, cache.stale().getFirst().cause().getClass());
    }

    /** A request that there is no place for is refused, whatever is stored. */
    @Test
    void noPlaceForTheRequestIsNotMadeUpFor() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(9, 1, 9, Long.MAX_VALUE));
        Stored.store(cache, INDEX, STALE);
        final var entry = entry(cache);
        final var holder = new FedUpstream(NEW);
        final var holding = cache.request(holder);
        TestCache.await(() -> cache.fills().pendingRequests() == 1);
        assertRefused(cache, INDEX, UNUSED, false, Reason.BUSY);
        assertRefused(cache, INDEX, UNUSED, true, Reason.BUSY);
        holder.send(NEW);
        holder.end();
        assertArrayEquals(NEW, holding.body());
        cache.assertNothingLeft();
        assertEquals(entry, entry(cache));
        assertEquals(List.of(), cache.stale());
    }

    /** The refresh ends in the copy, and there is still no place to read it. */
    @Test
    void noPlaceForTheReaderIsNotMadeUpFor() throws Exception {
        final var cache = new TestCache(this.root, TestCache.limits(9, 9, 1, Long.MAX_VALUE));
        Stored.store(cache, INDEX, STALE);
        final var entry = entry(cache);
        try (var _ = cache.open(Contents.sending(NEW, NEW))) {
            assertRefused(cache, INDEX, UNREACHABLE, false, Reason.BUSY);
        }
        cache.assertNothingLeft();
        assertEquals(entry, entry(cache));
    }

    /** New content above 64 KiB, which would be passed on as it arrives if there were no copy. */
    @Test
    void corruptRefreshGivesNobodyAnyOfIt() throws Exception {
        final var cache = this.cache();
        final var upstream = new FedUpstream(NEW);
        final var request = cache.request(INDEX, upstream);
        cache.awaitParked(1);
        upstream.send(Contents.corrupted(NEW));
        assertEquals(1, cache.fills().pendingRequests());
        assertEquals(0, request.received().length);
        upstream.end();
        assertArrayEquals(OLD, request.body());
        cache.assertNothingLeft();
        assertArrayEquals(OLD, cache.request(INDEX, UNUSED).body());
    }

    @ParameterizedTest
    @MethodSource("methods")
    void refreshedContentReplacesTheCopyAndIsCurrent(final boolean head) throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), head, NEW);
        cache.assertNothingLeft();
        assertServed(cache, INDEX, UNUSED, head, NEW);
        assertEquals(List.of(), cache.stale());
    }

    @ParameterizedTest
    @MethodSource("methods")
    void currentContentIsNotFetchedAgain(final boolean head) throws Exception {
        final var cache = new TestCache(this.root);
        Stored.store(cache, INDEX, Duration.ofMinutes(5));
        assertServed(cache, INDEX, UNUSED, head, OLD);
        cache.assertNothingLeft();
    }

    @Test
    void crowdSharesOneRefresh() throws Exception {
        final var cache = this.cache();
        final var upstream = new FedUpstream(NEW);
        final var requests = Stream.generate(() -> cache.request(INDEX, upstream)).limit(10).toList();
        cache.awaitParked(10);
        upstream.feed((buffer, offset) -> {
            throw new UpstreamUnavailableException("upstream.example: reset");
        });
        for (final var request : requests) {
            assertArrayEquals(OLD, request.body());
        }
        cache.assertNothingLeft();
        assertEquals(1, upstream.fetches());
        assertEquals(1, cache.stale().size());
    }

    @ParameterizedTest
    @MethodSource("methods")
    void listenerHearsOfLaterMirrorThatRefreshedTheCopy(final boolean head) throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, fromLaterMirror(Contents.sending(NEW, NEW)), head, NEW);
        cache.assertNothingLeft();
        assertEquals(List.of(new TestCache.LaterMirror(INDEX.key(), "mirror.example")), cache.laterMirrors());
    }

    /** New content above 64 KiB, which is passed on as it arrives. */
    @Test
    void listenerHearsOfLaterMirrorWhenNothingWasStored() throws Exception {
        final var cache = new TestCache(this.root);
        assertServed(cache, INDEX, fromLaterMirror(Contents.sending(NEW, NEW)), false, NEW);
        cache.assertNothingLeft();
        assertEquals(List.of(new TestCache.LaterMirror(INDEX.key(), "mirror.example")), cache.laterMirrors());
    }

    @ParameterizedTest
    @MethodSource("methods")
    void listenerHearsNothingOfContentThatNamesNoLaterMirror(final boolean head) throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, Contents.sending(NEW, NEW), head, NEW);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.laterMirrors());
    }

    @ParameterizedTest
    @MethodSource("methods")
    void listenerHearsNothingOfLaterMirrorWhoseBodyBrokeOff(final boolean head) throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, fromLaterMirror(Stored.cutOff()), head, OLD);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.laterMirrors());
    }

    /** The publication is what refuses a wrong digest. */
    @ParameterizedTest
    @MethodSource("methods")
    void listenerHearsNothingOfLaterMirrorWithWrongDigest(final boolean head) throws Exception {
        final var cache = this.cache();
        assertServed(cache, INDEX, fromLaterMirror(Contents.sending(Contents.corrupted(NEW), NEW)), head, OLD);
        cache.assertNothingLeft();
        assertEquals(List.of(), cache.laterMirrors());
    }

    /** Readers get the content while it arrives, and the publication still refuses it. */
    @Test
    void listenerHearsNothingOfRefusedLaterMirrorWhenNothingWasStored() throws Exception {
        final var cache = new TestCache(this.root);
        cache.request(INDEX, fromLaterMirror(Contents.sending(Contents.corrupted(NEW), NEW)))
                .failure(FillException.class);
        cache.assertNothingLeft();
        assertEquals(1, cache.failures().size());
        assertEquals(List.of(), cache.laterMirrors());
    }

    /** A listener that does not tell these apart from failures hears of them there, but not of a later mirror. */
    @Test
    void listenerHearsOfRefreshesAsFailuresUnlessItAsks() throws Exception {
        final var index = new InMemoryCacheIndex();
        final var store = BlobStore.open(this.root, index, TestCache.ROOMY, TestCache.NO_RULES);
        final var failures = new CopyOnWriteArrayList<IOException>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var fills = new CacheFills(store, FillLimits.of(Downloads.DEFAULTS),
                    (key, cause) -> failures.add(cause), executor);
            new Request(fills.request(INDEX, "client", fromLaterMirror(Contents.sending(OLD, OLD)))::open).body();
            index.age(INDEX.key(), STALE);
            assertArrayEquals(OLD,
                    new Request(
                            fills.request(INDEX, "client", Stored.breaking(new BrokenBodyException("broke off")))::open)
                            .body());
            new Request(fills.request(INDEX, "client", Stored.GONE)::open).failure(FillException.class);
        }
        assertEquals(List.of("broke off", "upstream.example: 404"),
                failures.stream().map(Throwable::getMessage).toList());
    }
}
