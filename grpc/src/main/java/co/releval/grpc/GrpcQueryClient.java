/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.grpc;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.okhttp.OkHttpChannelBuilder;
import io.grpc.stub.MetadataUtils;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import user_behavior_insights.v1.UserBehaviorInsightsServiceGrpc;

/**
 * Calls Releval's {@code TrackQuery} RPC over HTTP/2.
 *
 * <p>This class is shaded together with gRPC and protobuf, so its public API uses only JDK types and
 * {@link TrackQuery}. Calls are never retried, because Releval does not deduplicate tracked queries.
 */
public final class GrpcQueryClient implements AutoCloseable {
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final ManagedChannel channel;

    /** Creates a client for an {@code http} (plaintext HTTP/2) or {@code https} (TLS) endpoint. */
    public GrpcQueryClient(URI endpoint) {
        boolean tls = "https".equals(endpoint.getScheme());
        int port = endpoint.getPort() == -1 ? (tls ? 443 : 80) : endpoint.getPort();
        var builder = OkHttpChannelBuilder.forAddress(endpoint.getHost(), port).disableRetry();
        channel = (tls ? builder.useTransportSecurity() : builder.usePlaintext()).build();
    }

    /**
     * Sends one query.
     *
     * @return {@code false} if Releval rejected the bearer token, so the caller can renew it
     * @throws IOException if the RPC failed for any other reason
     */
    public boolean trackQuery(TrackQuery query, String bearerToken, Duration deadline) throws IOException {
        var headers = new Metadata();
        headers.put(AUTHORIZATION, "Bearer " + bearerToken);
        var stub = UserBehaviorInsightsServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS);
        try {
            stub.trackQuery(query.request());
            return true;
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.UNAUTHENTICATED) {
                return false;
            }
            // Status descriptions can echo request data, so report only the code.
            throw new IOException(
                    "Releval returned gRPC status " + e.getStatus().getCode());
        }
    }

    @Override
    public void close() {
        channel.shutdownNow();
        try {
            channel.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
