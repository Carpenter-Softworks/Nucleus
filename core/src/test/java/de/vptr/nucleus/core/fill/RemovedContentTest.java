package de.vptr.nucleus.core.fill;

import static de.vptr.nucleus.core.fill.Stored.EXPIRED;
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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.vptr.nucleus.core.fill.FillException.Reason;

/** What happens when the first mirror says that there is no such content, and for the minute after that. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RemovedContentTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);

    @TempDir
    private Path root;
    private TestCache cache;

    @BeforeEach
    void openCache() throws IOException {
        this.cache = new TestCache(this.root);
    }

    /** A GET or HEAD, of a copy that is stale or expired. */
    private static Stream<Arguments> copies() {
        return Stream.of(Arguments.of(false, STALE), Arguments.of(true, STALE), Arguments.of(false, EXPIRED),
                Arguments.of(true, EXPIRED));
    }

    @ParameterizedTest
    @MethodSource("copies")
    void removedContentIsDroppedAndNoOutageBringsItBack(final boolean head, final Duration age) throws Exception {
        Stored.store(this.cache, INDEX, age);
        assertRefused(this.cache, INDEX, GONE, head, Reason.NOT_FOUND);
        this.cache.assertNothingLeft();
        assertEquals(Optional.empty(), this.cache.index().find(INDEX.key()));
        assertEquals(1, this.cache.removals().size());
        assertEquals(INDEX.key(), this.cache.removals().getFirst().key());
        assertEquals("upstream.example: 404", this.cache.removals().getFirst().cause().getMessage());
        assertFalse(this.cache.removals().getFirst().kept());
        this.cache.passTime(MINUTE);
        assertRefused(this.cache, INDEX, UNREACHABLE, head, Reason.FAILED);
        this.cache.assertNothingLeft();
        assertEquals(List.of(), this.cache.stale());
    }

    @ParameterizedTest
    @MethodSource("copies")
    void keptContentIsServedWhateverItsAge(final boolean head, final Duration age) throws Exception {
        Stored.store(this.cache, KEPT, age);
        assertServed(this.cache, KEPT, GONE, head, OLD);
        this.cache.assertNothingLeft();
        assertTrue(this.cache.index().find(KEPT.key()).isPresent());
        assertEquals(1, this.cache.removals().size());
        assertTrue(this.cache.removals().getFirst().kept());
        // Without asking, and without telling again.
        assertServed(this.cache, KEPT, UNUSED, head, OLD);
        this.cache.assertNothingLeft();
        assertEquals(1, this.cache.removals().size());
        assertEquals(List.of(), this.cache.failures());
        assertEquals(List.of(), this.cache.stale());
    }

    /** Only the upstream's word keeps such content alive. */
    @Test
    void expiredKeptContentIsNotServedInAnOutage() throws Exception {
        Stored.store(this.cache, KEPT, EXPIRED);
        assertServed(this.cache, KEPT, GONE, false, OLD);
        this.cache.passTime(MINUTE);
        assertRefused(this.cache, KEPT, UNREACHABLE, false, Reason.FAILED);
        this.cache.assertNothingLeft();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void missingContentIsRememberedForMinuteThatAskingDoesNotRenew(final boolean head) throws Exception {
        assertRefused(this.cache, INDEX, GONE, head, Reason.NOT_FOUND);
        this.cache.passTime(MINUTE.minusNanos(1));
        assertRefused(this.cache, INDEX, UNUSED, head, Reason.NOT_FOUND);
        this.cache.passTime(Duration.ofNanos(1));
        assertServed(this.cache, INDEX, Contents.sending(OLD, OLD), head, OLD);
        this.cache.assertNothingLeft();
        assertEquals(List.of(), this.cache.failures());
        assertEquals(List.of(), this.cache.removals());
    }

    /** Stored again by some other way, such as another instance of the index, it is still not served. */
    @Test
    void rememberedContentIsNotServedUnlessTheRepositoryKeepsIt() throws Exception {
        Stored.store(this.cache, INDEX, STALE);
        final var entry = this.cache.index().find(INDEX.key()).orElseThrow();
        assertRefused(this.cache, INDEX, GONE, false, Reason.NOT_FOUND);
        this.cache.awaitFillsOver();
        this.cache.index().publish(INDEX.key(), entry);
        assertRefused(this.cache, INDEX, UNUSED, false, Reason.NOT_FOUND);
        this.cache.assertNothingLeft();
    }

    @Test
    void laterMirrorsAnswerWithoutCopyIsNotRemembered() throws Exception {
        assertRefused(this.cache, INDEX, () -> {
            throw FillException.notFoundAtFallback("mirror.example: 404");
        }, false, Reason.NOT_FOUND);
        assertServed(this.cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        this.cache.assertNothingLeft();
        assertEquals(List.of(), this.cache.failures());
        assertEquals(List.of(), this.cache.stale());
    }

    @Test
    void entryThatCannotBeDroppedFailsTheFill() throws Exception {
        Stored.store(this.cache, INDEX, STALE);
        final var broken = new IOException("The index is read-only");
        this.cache.index().beforeForget(() -> {
            throw broken;
        });
        final var failure = assertRefused(this.cache, INDEX, GONE, false, Reason.FAILED);
        final var cause = assertInstanceOf(IOException.class, failure.getCause());
        assertEquals("The upstream says that this content is gone, but its entry could not be removed",
                cause.getMessage());
        assertSame(broken, cause.getCause());
        this.cache.assertNothingLeft();
        assertEquals(List.of(cause), this.cache.failures());
        assertEquals(List.of(), this.cache.removals());
        this.cache.index().beforeForget(() -> {
        });
        // Not remembered, so the upstream is asked again.
        assertServed(this.cache, INDEX, Contents.sending(NEW, NEW), false, NEW);
        this.cache.assertNothingLeft();
    }
}
