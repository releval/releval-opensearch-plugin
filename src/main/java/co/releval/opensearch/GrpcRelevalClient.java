/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import co.releval.grpc.GrpcQueryClient;
import co.releval.grpc.TrackQuery;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;

/** Sends captures with Releval's {@code UserBehaviorInsightsService/TrackQuery} gRPC method. */
final class GrpcRelevalClient implements RelevalClient {
    private final GrpcQueryClient grpc;
    private final RelevalHttp oauthHttp;
    private final OAuthTokenProvider tokens;
    private final Duration deadline;

    GrpcRelevalClient(URI endpoint, RelevalHttp oauthHttp, OAuthTokenProvider tokens, Duration deadline) {
        this.grpc = Privileged.call(() -> new GrpcQueryClient(endpoint));
        this.oauthHttp = oauthHttp;
        this.tokens = tokens;
        this.deadline = deadline;
    }

    /** Builds the protobuf {@code TrackQueryRequest}, which the gRPC stub serializes when it is sent. */
    @Override
    public Request newRequest(QueryCapture capture, List<String> hitIds) {
        return new GrpcRequest(TrackQuery.builder(capture.userQuery())
                .queryId(capture.queryId())
                .queryResponseId(capture.queryResponseId())
                .application(capture.application())
                .clientId(capture.clientId())
                .objectIdField(capture.objectIdField())
                .timestamp(capture.timestamp())
                .queryAttributes(capture.queryAttributes())
                .hitIds(hitIds)
                .build());
    }

    @Override
    public void close() {
        try {
            Privileged.run(grpc::close);
        } finally {
            oauthHttp.close();
        }
    }

    private final class GrpcRequest implements Request {
        private final TrackQuery query;

        GrpcRequest(TrackQuery query) {
            this.query = query;
        }

        @Override
        public int size() {
            return query.serializedSize();
        }

        @Override
        public void send() throws IOException {
            tokens.call(token -> Privileged.callIO(() -> grpc.trackQuery(query, token, deadline)));
        }
    }
}
