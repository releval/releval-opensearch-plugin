/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch.it;

import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Volume;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.jspecify.annotations.Nullable;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

/**
 * A disposable Releval deployment: Postgres, ClickHouse and Releval on a private Docker network, and an App Client
 * whose credentials every OpenSearch node shares.
 *
 * <p>Releval serves OAuth and JSON at {@link #HTTP_URL} and plaintext gRPC at {@link #GRPC_URL}. {@link #tls()}
 * starts a second Releval instance, on the same databases, that serves both over TLS at {@link #TLS_URL}.
 */
final class RelevalStack implements AutoCloseable {
    static final String HTTP_URL = "http://releval:8080/";
    static final String GRPC_URL = "http://releval:8081/";
    static final String TLS_URL = "https://releval-tls:8443/";

    /** How long a container may take to become ready, which allows for CI runners with only two CPUs. */
    static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(3);

    record AppClient(String clientId, String clientSecret) {}

    private static final String IMAGE = System.getProperty("tests.releval.image");
    private static final String PASSWORD = "Integration-Tests-9!";
    private static final String ADMIN_EMAIL = "integration-tests@releval.example";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Network network = Network.newNetwork();
    /** Releval instances share their Data Protection keys, which encrypt App Client secrets in Postgres. */
    private final String keysVolume = "releval-keys-" + UUID.randomUUID();

    private final List<GenericContainer<?>> containers = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .cookieHandler(new CookieManager())
            .build();
    private final GenericContainer<?> releval;
    private final URI apiUri;
    private final AppClient appClient;
    private @Nullable TlsCertificate certificate;

    static RelevalStack start() {
        return new RelevalStack();
    }

    private RelevalStack() {
        try {
            startDatabases();
            releval = relevalContainer("releval")
                    .withEnv("Kestrel__Endpoints__Http__Url", "http://0.0.0.0:8080")
                    .withEnv("Kestrel__Endpoints__Http__Protocols", "Http1")
                    .withEnv("Kestrel__Endpoints__Grpc__Url", "http://0.0.0.0:8081")
                    .withEnv("Kestrel__Endpoints__Grpc__Protocols", "Http2")
                    .withEnv("RELEVAL_INITIAL_ADMIN_EMAIL", ADMIN_EMAIL)
                    .withEnv("RELEVAL_INITIAL_ADMIN_PASSWORD", PASSWORD)
                    .withExposedPorts(8080)
                    .waitingFor(Wait.forHttp("/.well-known/jwks.json").forPort(8080));
            releval.start();
            apiUri = URI.create("http://" + releval.getHost() + ":" + releval.getMappedPort(8080) + "/");
            // The tests read captures with the administrator's session, so only the plugin requests tokens.
            post("api/v1/auth/login", Map.of("email", ADMIN_EMAIL, "password", PASSWORD));
            var created = post(
                    "api/v1/app-clients",
                    Map.of(
                            "name", "OpenSearch nodes",
                            "description", "Shared by every node in the plugin's integration tests",
                            "roles", List.of("Member")));
            appClient = new AppClient(
                    created.get("client_id").asText(),
                    created.get("client_secret").asText());
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    private void startDatabases() {
        // Labelled like Testcontainers' own resources, so they are removed even if this JVM dies.
        DockerClientFactory.instance()
                .client()
                .createVolumeCmd()
                .withName(keysVolume)
                .withLabels(DockerClientFactory.DEFAULT_LABELS)
                .exec();

        container("postgres", "postgres:18.3")
                .withEnv("POSTGRES_DB", "releval")
                .withEnv("POSTGRES_PASSWORD", PASSWORD)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2))
                .start();

        var clickhouse = container("clickhouse", "clickhouse/clickhouse-server:25.8.22")
                .withEnv("CLICKHOUSE_PASSWORD", PASSWORD)
                .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
                .withCopyToContainer(Transferable.of("""
                                <clickhouse>
                                  <max_server_memory_usage>1073741824</max_server_memory_usage>
                                  <background_schedule_pool_size>4</background_schedule_pool_size>
                                </clickhouse>
                                """), "/etc/clickhouse-server/config.d/integration-tests.xml")
                .withExposedPorts(8123)
                .waitingFor(Wait.forHttp("/ping").forPort(8123));
        clickhouse.start();
        // Releval runs workspace queries, which these tests use for their assertions, as a read-only user.
        clickhouse("CREATE USER releval_query IDENTIFIED BY '" + PASSWORD + "'; "
                + "GRANT SELECT ON default.* TO releval_query;");
    }

    private GenericContainer<?> relevalContainer(String alias) {
        return container(alias, IMAGE)
                .withEnv("ACCEPT_EULA", "Y")
                .withEnv(
                        "ConnectionStrings__Postgres",
                        "Host=postgres;Port=5432;Database=releval;Username=postgres;Password=" + PASSWORD)
                .withEnv(
                        "ConnectionStrings__ClickHouse",
                        "Host=clickhouse;Port=8123;Database=default;Username=default;Password=" + PASSWORD
                                + ";Compression=false")
                .withEnv(
                        "ConnectionStrings__ClickHouseReadonly",
                        "Host=clickhouse;Port=8123;Database=default;Username=releval_query;Password=" + PASSWORD
                                + ";Compression=false")
                .withEnv("JwtSettings__Issuer", "https://releval.example")
                .withEnv("JwtSettings__Audience", "https://releval.example")
                .withEnv("Logging__LogLevel__Default", "Warning")
                .withCreateContainerCmdModifier(create -> Objects.requireNonNull(create.getHostConfig())
                        .withBinds(new Bind(keysVolume, new Volume("/app/keys"))));
    }

    private GenericContainer<?> container(String alias, String image) {
        var container = new StackContainer(image).withNetwork(network).withNetworkAliases(alias);
        containers.add(container);
        return container;
    }

    private static final class StackContainer extends GenericContainer<StackContainer> {
        StackContainer(String image) {
            super(image);
        }

        @Override
        protected void configure() {
            // Set as the container starts, because a wait strategy given to waitingFor replaces the timeout set
            // before it.
            withStartupTimeout(STARTUP_TIMEOUT);
        }
    }

    Network network() {
        return network;
    }

    AppClient appClient() {
        return appClient;
    }

    /**
     * Starts the TLS instance, if it isn't already running, and returns its certificate.
     *
     * <p>Releval redirects plain HTTP to HTTPS whenever it listens on an HTTPS endpoint, so TLS needs an instance
     * of its own. It shares the databases, and so the App Client and captured queries, of the first.
     */
    synchronized TlsCertificate tls() {
        if (certificate == null) {
            var tls = TlsCertificate.forHost("releval-tls");
            relevalContainer("releval-tls")
                    .withEnv("MigrateOnStartup", "false")
                    .withEnv("Kestrel__Endpoints__Https__Url", "https://0.0.0.0:8443")
                    .withEnv("Kestrel__Endpoints__Https__Protocols", "Http1AndHttp2")
                    .withEnv("Kestrel__Endpoints__Https__Certificate__Path", "/tls/releval.crt")
                    .withEnv("Kestrel__Endpoints__Https__Certificate__KeyPath", "/tls/releval.key")
                    .withCopyToContainer(Transferable.of(tls.certificatePem(), 0644), "/tls/releval.crt")
                    .withCopyToContainer(Transferable.of(tls.privateKeyPem(), 0644), "/tls/releval.key")
                    .withExposedPorts(8443)
                    .waitingFor(Wait.forHttps("/.well-known/jwks.json")
                            .forPort(8443)
                            .allowInsecure())
                    .start();
            certificate = tls;
        }
        return certificate;
    }

    /** Every query Releval has recorded, read through its query API. */
    List<CapturedQuery> queries() {
        var result = post("api/v1/ubi/query", Map.of("query", """
                SELECT query_id, query_response_id, user_query, application, client_id, object_id_field,
                       query_response_hit_ids, toString(query_attributes) AS query_attributes,
                       formatDateTime(timestamp, '%Y-%m-%dT%H:%i:%SZ', 'UTC') AS timestamp
                FROM ubi_queries
                """));
        return StreamSupport.stream(result.get("data").spliterator(), false)
                .map(CapturedQuery::from)
                .toList();
    }

    /**
     * Sends a marked search to each node, waits until Releval has recorded all of them, and returns every other
     * captured query.
     *
     * <p>Each node delivers with one worker, in order, so a node's earlier captures have been delivered, or have
     * failed, by the time its sentinel arrives. Assertions about what was not captured rely on this.
     */
    List<CapturedQuery> capturedBefore(String index, OpenSearchClient... nodes) {
        var sentinels = new ArrayList<String>();
        for (var node : nodes) {
            var sentinel = "sentinel-" + UUID.randomUUID();
            node.search(index, """
                    {"size": 0, "ext": {"releval": {"user_query": "%s"}}}
                    """.formatted(sentinel));
            sentinels.add(sentinel);
        }
        var queries = await("sentinel queries in Releval")
                .atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofMillis(250))
                .until(
                        this::queries,
                        recorded -> recorded.stream()
                                .map(CapturedQuery::userQuery)
                                .toList()
                                .containsAll(sentinels));
        return queries.stream()
                .filter(query -> !sentinels.contains(query.userQuery()))
                .toList();
    }

    void deleteQueries() {
        clickhouse("TRUNCATE TABLE default.ubi_queries");
    }

    /** Freezes Releval's processes, so it accepts connections but never responds. */
    void pause() {
        DockerClientFactory.instance()
                .client()
                .pauseContainerCmd(releval.getContainerId())
                .exec();
    }

    void unpause() {
        DockerClientFactory.instance()
                .client()
                .unpauseContainerCmd(releval.getContainerId())
                .exec();
    }

    private void clickhouse(String sql) {
        try {
            var result = containers.stream()
                    .filter(container -> container.getNetworkAliases().contains("clickhouse"))
                    .findFirst()
                    .orElseThrow()
                    .execInContainer("clickhouse-client", "--password", PASSWORD, "--multiquery", "--query", sql);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("ClickHouse failed to run SQL: " + result.getStderr());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private JsonNode post(String path, Object body) {
        try {
            var request = HttpRequest.newBuilder(apiUri.resolve(path))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException(
                        "Releval " + path + " returned " + response.statusCode() + ": " + response.body());
            }
            return response.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Saves each container's log for diagnosis, then removes the containers and network. */
    @Override
    public void close() {
        http.close();
        var reversed = new ArrayList<>(containers);
        Collections.reverse(reversed);
        for (var container : reversed) {
            Logs.save(container, container.getNetworkAliases().getLast());
            container.stop();
        }
        network.close();
        try {
            DockerClientFactory.instance().client().removeVolumeCmd(keysVolume).exec();
        } catch (RuntimeException e) {
            System.err.println("Could not remove the " + keysVolume + " volume: " + e);
        }
    }

    /** Writes container logs where Gradle keeps the test reports. */
    static final class Logs {
        static void save(GenericContainer<?> container, String name) {
            if (!container.isRunning()) {
                return;
            }
            try {
                var directory = Path.of(System.getProperty("tests.logs.dir"));
                Files.createDirectories(directory);
                Files.writeString(directory.resolve(name + ".log"), container.getLogs());
            } catch (IOException | RuntimeException e) {
                System.err.println("Could not save the log of " + name + ": " + e);
            }
        }

        private Logs() {}
    }
}
