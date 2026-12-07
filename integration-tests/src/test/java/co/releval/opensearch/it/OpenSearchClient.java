/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch.it;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import org.jspecify.annotations.Nullable;

/** Calls OpenSearch's REST API the way an application would. */
final class OpenSearchClient {
    /** An OpenSearch response. Requests that fail at the HTTP level still return one. */
    record Response(int status, JsonNode body) {
        /** Returns the body, failing the test unless the request succeeded. */
        JsonNode successful() {
            if (status / 100 != 2) {
                throw new AssertionError("OpenSearch returned " + status + ": " + body);
            }
            return body;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http;
    private final URI baseUri;
    private final @Nullable String authorization;

    /** A client for a node without the Security plugin. */
    OpenSearchClient(URI baseUri) {
        this(baseUri, null);
    }

    /** A client for a node with the Security plugin, which authenticates as {@code user}. */
    OpenSearchClient(URI baseUri, String user, String password) {
        this(baseUri, "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(UTF_8)));
    }

    private OpenSearchClient(URI baseUri, @Nullable String authorization) {
        this.baseUri = baseUri;
        this.authorization = authorization;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .sslContext(demoCertificateContext())
                .build();
    }

    /** Searches {@code index}, failing the test if the search fails. */
    JsonNode search(String index, String body) {
        return send("POST", "/" + index + "/_search", body, "application/json").successful();
    }

    /** Runs a multi-search from newline-delimited JSON, failing the test if the request fails. */
    JsonNode multiSearch(String ndjson) {
        return send("POST", "/_msearch", ndjson, "application/x-ndjson").successful();
    }

    Response post(String path, String body) {
        return send("POST", path, body, "application/json");
    }

    Response put(String path, String body) {
        return send("PUT", path, body, "application/json");
    }

    Response get(String path) {
        return send("GET", path, null, "application/json");
    }

    private Response send(String method, String path, @Nullable String body, String contentType) {
        var request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", contentType)
                .method(
                        method,
                        body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        try {
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            var json = response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body());
            return new Response(response.statusCode(), json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Accepts the Security plugin's self-signed demo certificate, which only these disposable nodes use. */
    private static SSLContext demoCertificateContext() {
        try {
            var context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new TrustingTrustManager()}, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class TrustingTrustManager extends X509ExtendedTrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {}

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {}

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
