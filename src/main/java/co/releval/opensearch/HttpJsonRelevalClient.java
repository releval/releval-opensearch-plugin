/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.opensearch.common.xcontent.json.JsonXContent;
import org.opensearch.core.common.bytes.BytesReference;
import org.opensearch.core.xcontent.XContentBuilder;

/** Sends captures to Releval's {@code POST api/v1/ubi/track-query} JSON API. */
final class HttpJsonRelevalClient implements RelevalClient {
    private final URI endpoint;
    private final RelevalHttp http;
    private final OAuthTokenProvider tokens;

    HttpJsonRelevalClient(URI baseUri, RelevalHttp http, OAuthTokenProvider tokens) {
        this.endpoint = baseUri.resolve("api/v1/ubi/track-query");
        this.http = http;
        this.tokens = tokens;
    }

    /** Writes the JSON form of {@code TrackQueryRequest}, leaving out absent optional fields. */
    @Override
    public Request newRequest(QueryCapture capture, List<String> hitIds) throws IOException {
        try (XContentBuilder json = JsonXContent.contentBuilder()) {
            json.startObject();
            json.field("timestamp", capture.timestamp().toString());
            optionalField(json, "application", capture.application());
            json.field("query_id", capture.queryId());
            optionalField(json, "client_id", capture.clientId());
            json.field("user_query", capture.userQuery());
            if (!capture.queryAttributes().isEmpty()) {
                json.field("query_attributes", capture.queryAttributes());
            }
            json.field("query_response_id", capture.queryResponseId());
            json.field("query_response_hit_ids", hitIds);
            optionalField(json, "object_id_field", capture.objectIdField());
            json.endObject();
            return new JsonRequest(BytesReference.toBytes(BytesReference.bytes(json)));
        }
    }

    @Override
    public void close() {
        http.close();
    }

    private static void optionalField(XContentBuilder json, String name, @Nullable String value) throws IOException {
        if (value != null) {
            json.field(name, value);
        }
    }

    private final class JsonRequest implements Request {
        private final byte[] body;

        JsonRequest(byte[] body) {
            this.body = body;
        }

        @Override
        public int size() {
            return body.length;
        }

        @Override
        public void send() throws IOException {
            tokens.call(token -> {
                var request = http.post(endpoint, "application/json", HttpRequest.BodyPublishers.ofByteArray(body))
                        .header("Authorization", "Bearer " + token)
                        .build();
                var response = http.send(request);
                if (response.status() == 401) {
                    return false;
                }
                if (!response.successful()) {
                    throw new IOException("Releval returned HTTP " + response.status() + " for a captured query");
                }
                return true;
            });
        }
    }
}
