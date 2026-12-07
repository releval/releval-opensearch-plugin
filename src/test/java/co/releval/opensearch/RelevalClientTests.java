/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.releval.opensearch.OAuthTokenProvider.Credentials;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.opensearch.common.SuppressForbidden;
import org.opensearch.common.settings.Settings;

/** Exercises the HTTP JSON transport and OAuth against an in-process HTTP server. */
@SuppressForbidden(reason = "The JDK's HTTP server stands in for Releval")
class RelevalClientTests {
    private static final Credentials CREDENTIALS = new Credentials("client", "secret");
    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");

    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sendsTheJsonTrackQueryRequest() throws IOException {
        var bodies = new CopyOnWriteArrayList<String>();
        server.createContext("/oauth2/token", exchange -> respond(exchange, 200, token("token")));
        server.createContext("/api/v1/ubi/track-query", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("application/json");
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{}");
        });

        try (var client = client(Duration.ofSeconds(2))) {
            var request = client.newRequest(capture(), List.of("a", "b"));
            request.send();

            assertThat(bodies).singleElement().satisfies(body -> {
                assertThat(request.size()).isEqualTo(body.getBytes(StandardCharsets.UTF_8).length);
                assertThat(Json.parse(body))
                        .isEqualTo(Map.of(
                                "timestamp", "2026-12-07T00:00:00Z",
                                "application", "catalog",
                                "query_id", "q1",
                                "client_id", "browser",
                                "user_query", "coats",
                                "query_attributes", Map.of("cohort", 2),
                                "query_response_id", "r1",
                                "query_response_hit_ids", List.of("a", "b"),
                                "object_id_field", "sku"));
            });
        }
    }

    @Test
    void leavesAbsentFieldsOutOfTheJson() throws IOException {
        var bodies = new CopyOnWriteArrayList<String>();
        server.createContext("/oauth2/token", exchange -> respond(exchange, 200, token("token")));
        server.createContext("/api/v1/ubi/track-query", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{}");
        });

        try (var client = client(Duration.ofSeconds(2))) {
            send(client);
        }

        assertThat(bodies)
                .singleElement()
                .satisfies(body -> assertThat(Json.parse(body))
                        .containsOnlyKeys(
                                "timestamp", "query_id", "user_query", "query_response_id", "query_response_hit_ids")
                        .containsEntry("query_response_hit_ids", List.of()));
    }

    @Test
    void authenticatesOnceAndRenewsTheTokenOnceWhenRejected() throws IOException {
        var tokens = new AtomicInteger();
        var authorizations = new CopyOnWriteArrayList<String>();
        server.createContext(
                "/oauth2/token", exchange -> respond(exchange, 200, token("token" + tokens.incrementAndGet())));
        server.createContext("/api/v1/ubi/track-query", exchange -> {
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, authorizations.size() == 2 ? 401 : 200, "{}");
        });

        try (var client = client(Duration.ofSeconds(2))) {
            send(client);
            send(client);
            send(client);
        }

        assertThat(tokens).hasValue(2);
        assertThat(authorizations).containsExactly("Bearer token1", "Bearer token1", "Bearer token2", "Bearer token2");
    }

    @Test
    void sendsTheClientCredentialsGrantFormEncoded() throws IOException {
        var form = new CopyOnWriteArrayList<String>();
        server.createContext("/oauth2/token", exchange -> {
            form.add(exchange.getRequestHeaders().getFirst("Content-Type"));
            form.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, token("token"));
        });
        server.createContext("/api/v1/ubi/track-query", exchange -> respond(exchange, 200, "{}"));

        try (var client =
                RelevalClient.create(settings(Duration.ofSeconds(2)), new Credentials("app client", "s&cr=t"))) {
            send(client);
        }

        assertThat(form)
                .containsExactly(
                        "application/x-www-form-urlencoded",
                        "grant_type=client_credentials&client_id=app+client&client_secret=s%26cr%3Dt");
    }

    @Test
    void abandonsStalledRequestsAtTheDeadline() throws IOException {
        var release = new CountDownLatch(1);
        server.createContext("/oauth2/token", exchange -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });

        try (var client = client(Duration.ofMillis(300))) {
            long started = System.nanoTime();

            assertThatThrownBy(() -> send(client)).isInstanceOf(IOException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        } finally {
            release.countDown();
        }
    }

    @Test
    void neitherRetriesFailuresNorFollowsRedirects() throws IOException {
        var captures = new AtomicInteger();
        server.createContext("/oauth2/token", exchange -> respond(exchange, 200, token("token")));
        server.createContext("/api/v1/ubi/track-query", exchange -> {
            exchange.getResponseHeaders().set("Location", "/redirected");
            respond(exchange, captures.incrementAndGet() == 1 ? 503 : 307, "");
        });
        server.createContext("/redirected", exchange -> respond(exchange, 200, "{}"));

        try (var client = client(Duration.ofSeconds(2))) {
            assertThatThrownBy(() -> send(client)).hasMessageContaining("HTTP 503");
            assertThatThrownBy(() -> send(client)).hasMessageContaining("HTTP 307");
        }

        assertThat(captures).hasValue(2);
    }

    @Test
    void rejectsOversizedAndUnusableTokenResponses() throws IOException {
        var responses = List.of(
                "{\"access_token\":\"" + "x".repeat(RelevalHttp.MAX_BODY_BYTES) + "\"}",
                "{\"access_token\":\"\",\"expires_in\":3600,\"token_type\":\"Bearer\"}",
                "{\"access_token\":\"token\",\"expires_in\":3600,\"token_type\":\"MAC\"}",
                "not json");
        var calls = new AtomicInteger();
        server.createContext(
                "/oauth2/token", exchange -> respond(exchange, 200, responses.get(calls.getAndIncrement())));

        for (int i = 0; i < responses.size(); i++) {
            try (var client = client(Duration.ofSeconds(2))) {
                assertThatThrownBy(() -> send(client)).isInstanceOf(IOException.class);
            }
        }

        assertThat(calls).hasValue(responses.size());
    }

    @Test
    void waitsBeforeRequestingAnotherTokenAfterAFailure() throws IOException {
        var calls = new AtomicInteger();
        server.createContext("/oauth2/token", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 500, "");
        });

        try (var client = client(Duration.ofSeconds(2))) {
            assertThatThrownBy(() -> send(client)).hasMessageContaining("HTTP 500");
            assertThatThrownBy(() -> send(client)).hasMessageContaining("failed recently");
        }

        assertThat(calls).hasValue(1);
    }

    @Test
    void createsTheConfiguredTransport() throws IOException {
        var grpcSettings = Settings.builder()
                .put(settings(Duration.ofSeconds(1)))
                .put("releval.transport", "grpc")
                .build();

        try (var http = client(Duration.ofSeconds(1));
                var grpc = RelevalClient.create(grpcSettings, CREDENTIALS)) {
            assertThat(http).isInstanceOf(HttpJsonRelevalClient.class);
            assertThat(grpc).isInstanceOf(GrpcRelevalClient.class);
            assertThat(grpc.newRequest(capture(), List.of("a", "b")).size()).isPositive();
        }
    }

    /** Sends a minimal capture. */
    private static void send(RelevalClient client) throws IOException {
        client.newRequest(QueryCapture.from(Searches.releval("{\"user_query\":\"q\"}"), NOW), List.of())
                .send();
    }

    private static QueryCapture capture() throws IOException {
        return QueryCapture.from(Searches.releval("""
                        {"user_query":"coats","query_id":"q1","query_response_id":"r1","application":"catalog",
                         "client_id":"browser","object_id_field":"sku","query_attributes":{"cohort":2}}
                        """), NOW);
    }

    private RelevalClient client(Duration requestTimeout) {
        return RelevalClient.create(settings(requestTimeout), CREDENTIALS);
    }

    private Settings settings(Duration requestTimeout) {
        return Settings.builder()
                .put("releval.url", "http://127.0.0.1:" + server.getAddress().getPort())
                .put("releval.request_timeout", requestTimeout.toMillis() + "ms")
                .build();
    }

    private static String token(String value) {
        return "{\"access_token\":\"" + value + "\",\"expires_in\":3600,\"token_type\":\"Bearer\"}";
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
