package de.vptr.nucleus.app.fixture;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.common.annotation.NonBlocking;
import io.smallrye.common.annotation.RunOnVirtualThread;

/**
 * Deliberate violations of the threading-model fence, never scanned as production code. Without a {@code @Path} on the
 * class, Quarkus serves none of it.
 */
public final class ThreadingFixture {

    private ThreadingFixture() {
    }

    @GET
    public static void get() {
    }

    @Path("locator")
    public static Object locator() {
        return "child";
    }

    /** No violation. */
    @GET
    @RunOnVirtualThread
    public static void onVirtualThread() {
    }

    @GET
    public static CompletionStage<String> completionStage() {
        return CompletableFuture.completedStage("x");
    }

    @GET
    public static CompletableFuture<String> completableFuture() {
        return CompletableFuture.completedFuture("x");
    }

    @GET
    public static Flow.Publisher<String> flowPublisher() {
        return new SubmissionPublisher<>();
    }

    @GET
    public static Publisher<String> publisher() {
        return Subscriber::onComplete;
    }

    @GET
    @NonBlocking
    public static void nonBlocking() {
    }

    @GET
    @Blocking
    public static void blocking() {
    }

    /** What {@code FillResponder} may use, in another class. */
    public static Object unpooled(final byte[] content) {
        return Unpooled.wrappedBuffer(content);
    }

    public static Object otherNetty(final byte[] content) {
        return ByteBufUtil.hexDump(content);
    }

    /** No violation: the class says where its methods run. */
    @RunOnVirtualThread
    public static final class OnVirtualThreads {

        private OnVirtualThreads() {
        }

        @GET
        public static void get() {
        }
    }
}
