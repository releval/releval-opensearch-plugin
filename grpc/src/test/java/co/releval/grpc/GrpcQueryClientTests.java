/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import user_behavior_insights.v1.UserBehaviorInsights.TrackQueryRequest;
import user_behavior_insights.v1.UserBehaviorInsights.TrackQueryResponse;
import user_behavior_insights.v1.UserBehaviorInsightsServiceGrpc.UserBehaviorInsightsServiceImplBase;

class GrpcQueryClientTests {
    private static final TrackQuery MINIMAL = TrackQuery.builder("q").build();
    private static final Duration DEADLINE = Duration.ofSeconds(2);

    @Test
    void sendsTheQueryWithTheBearerTokenOverHttp2() throws Exception {
        var received = new AtomicReference<TrackQueryRequest>();
        var query = TrackQuery.builder("winter coat")
                .queryId("q1")
                .queryResponseId("r1")
                .timestamp(Instant.parse("2026-12-07T01:02:03Z"))
                .queryAttributes(Map.of("experiment", Map.of("active", true)))
                .hitIds(List.of("sku-2", "sku-1"))
                .build();
        try (var server = new Receiver(accept(received))) {
            assertThat(server.client.trackQuery(query, "secret-token", DEADLINE))
                    .isTrue();

            assertThat(server.authorization.get()).isEqualTo("Bearer secret-token");
            assertThat(received.get()).isEqualTo(query.request());
        }
    }

    @Test
    void reportsRejectedTokensWithoutRetrying() throws Exception {
        var calls = new AtomicInteger();
        try (var server = new Receiver((request, reply) -> {
            calls.incrementAndGet();
            reply.onError(Status.UNAUTHENTICATED.asRuntimeException());
        })) {
            assertThat(server.client.trackQuery(MINIMAL, "expired", DEADLINE)).isFalse();
            assertThat(calls).hasValue(1);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Status.Code.class,
            names = {"UNAVAILABLE", "PERMISSION_DENIED", "INVALID_ARGUMENT"})
    void failsOnOtherErrorsWithoutRetryingOrRevealingTheirDescription(Status.Code code) throws Exception {
        var calls = new AtomicInteger();
        try (var server = new Receiver((request, reply) -> {
            calls.incrementAndGet();
            reply.onError(
                    Status.fromCode(code).withDescription("private query data").asRuntimeException());
        })) {
            assertThatThrownBy(() -> server.client.trackQuery(MINIMAL, "token", DEADLINE))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining(code.name())
                    .hasMessageNotContaining("private query data");
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void cancelsStalledCallsAtTheDeadline() throws Exception {
        var cancelled = new CountDownLatch(1);
        try (var server = new Receiver(
                (request, reply) -> Context.current().addListener(context -> cancelled.countDown(), Runnable::run))) {
            long started = System.nanoTime();

            assertThatThrownBy(() -> server.client.trackQuery(MINIMAL, "token", Duration.ofMillis(300)))
                    .hasMessageContaining("DEADLINE_EXCEEDED");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
            assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void rejectsCallsAfterClose() throws Exception {
        try (var server = new Receiver(accept(new AtomicReference<>()))) {
            assertThat(server.client.trackQuery(MINIMAL, "token", DEADLINE)).isTrue();

            server.client.close();

            assertThatThrownBy(() -> server.client.trackQuery(MINIMAL, "token", DEADLINE))
                    .isInstanceOf(IOException.class);
        }
    }

    private static BiConsumer<TrackQueryRequest, StreamObserver<TrackQueryResponse>> accept(
            AtomicReference<TrackQueryRequest> received) {
        return (request, reply) -> {
            received.set(request);
            reply.onNext(TrackQueryResponse.getDefaultInstance());
            reply.onCompleted();
        };
    }

    /** A plaintext endpoint's URI, which puts brackets around an IPv6 address. */
    private static URI uri(InetAddress address, int port) {
        try {
            return new URI("http", null, address.getHostAddress(), port, null, null, null);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** An in-process plaintext HTTP/2 server for the TrackQuery RPC, with a client connected to it. */
    private static final class Receiver implements AutoCloseable {
        final AtomicReference<String> authorization = new AtomicReference<>();
        final GrpcQueryClient client;
        private final Server server;

        Receiver(BiConsumer<TrackQueryRequest, StreamObserver<TrackQueryResponse>> handler) throws IOException {
            var loopback = InetAddress.getLoopbackAddress();
            server = NettyServerBuilder.forAddress(new InetSocketAddress(loopback, 0))
                    .directExecutor()
                    .intercept(new ServerInterceptor() {
                        @Override
                        public <Q, R> ServerCall.Listener<Q> interceptCall(
                                ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
                            authorization.set(
                                    headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)));
                            return next.startCall(call, headers);
                        }
                    })
                    .addService(new UserBehaviorInsightsServiceImplBase() {
                        @Override
                        public void trackQuery(TrackQueryRequest request, StreamObserver<TrackQueryResponse> reply) {
                            handler.accept(request, reply);
                        }
                    })
                    .build()
                    .start();
            client = new GrpcQueryClient(uri(loopback, server.getPort()));
        }

        @Override
        public void close() {
            client.close();
            server.shutdownNow();
            try {
                server.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
