/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import co.releval.opensearch.OAuthTokenProvider.Credentials;
import java.io.Closeable;
import java.io.IOException;
import java.util.List;
import org.opensearch.common.settings.Settings;

/** Delivers captured queries to Releval over the transport chosen by {@code releval.transport}. */
sealed interface RelevalClient extends Closeable permits HttpJsonRelevalClient, GrpcRelevalClient {
    /** A transport's request for one capture, built when the search completes and sent from the queue. */
    interface Request {
        /** The request's encoded size, which counts against the queue's byte limits. */
        int size();

        /** Sends the request to Releval, once. */
        void send() throws IOException;
    }

    /** Builds this transport's {@code TrackQueryRequest} for a capture and its ordered hit IDs. */
    Request newRequest(QueryCapture capture, List<String> hitIds) throws IOException;

    static RelevalClient create(Settings settings, Credentials credentials) {
        var baseUri = RelevalSettings.baseUri(settings);
        var http = new RelevalHttp(settings);
        try {
            var tokens = new OAuthTokenProvider(baseUri, credentials, http);
            return switch (RelevalSettings.TRANSPORT.get(settings)) {
                case HTTP -> new HttpJsonRelevalClient(baseUri, http, tokens);
                case GRPC ->
                    new GrpcRelevalClient(
                            RelevalSettings.grpcUri(settings), http, tokens, RelevalSettings.requestTimeout(settings));
            };
        } catch (RuntimeException e) {
            http.close();
            throw e;
        }
    }
}
