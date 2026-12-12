/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch.it;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Ulimit;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;

/**
 * An OpenSearch node, from the official image, with the plugin ZIP under test installed and capture enabled.
 *
 * <p>Nodes deliver with a single worker so that captures arrive in order; see
 * {@link RelevalStack#capturedBefore(String, OpenSearchClient...)}.
 */
final class OpenSearchNode extends GenericContainer<OpenSearchNode> {
    static final String ADMIN_PASSWORD = "Integration-Tests-9!";

    /** Built once per test run. */
    private static final ImageFromDockerfile IMAGE = new ImageFromDockerfile()
            .withFileFromPath("releval.zip", Path.of(System.getProperty("tests.plugin.zip")))
            .withDockerfileFromBuilder(dockerfile -> dockerfile
                    .from("opensearchproject/opensearch:" + System.getProperty("tests.opensearch.version"))
                    .copy("releval.zip", "/tmp/releval.zip")
                    .run("bin/opensearch-plugin install --batch file:/tmp/releval.zip")
                    .build());

    /** Adds the App Client credentials to the keystore, as an operator would, then starts OpenSearch. */
    private static final String START = """
            set -e
            printf '%s' "$RELEVAL_CLIENT_ID" | bin/opensearch-keystore add --stdin --force releval.oauth.client_id
            printf '%s' "$RELEVAL_CLIENT_SECRET" | bin/opensearch-keystore add --stdin --force releval.oauth.client_secret
            unset RELEVAL_CLIENT_ID RELEVAL_CLIENT_SECRET
            exec ./opensearch-docker-entrypoint.sh opensearch
            """;

    private final String name;
    private final List<String> javaOptions = new ArrayList<>(List.of("-Xms512m", "-Xmx512m"));
    private boolean secured;

    OpenSearchNode(String name, RelevalStack releval) {
        super(IMAGE);
        this.name = name;
        withNetwork(releval.network());
        withNetworkAliases(name);
        withEnv("node.name", name);
        // Skip the host's vm.max_map_count bootstrap check, so the tests run on any Docker host.
        withEnv("node.store.allow_mmap", "false");
        withEnv("discovery.type", "single-node");
        withEnv("DISABLE_SECURITY_PLUGIN", "true");
        withEnv("DISABLE_INSTALL_DEMO_CONFIG", "true");
        withEnv("RELEVAL_CLIENT_ID", releval.appClient().clientId());
        withEnv("RELEVAL_CLIENT_SECRET", releval.appClient().clientSecret());
        withSetting("releval.enabled", "true");
        withSetting("releval.workers", "1");
        // Logs the cause of every failed delivery.
        withSetting("logger.co.releval.opensearch", "debug");
        withCommand("bash", "-c", START);
        withExposedPorts(9200);
        withCreateContainerCmdModifier(create -> Objects.requireNonNull(create.getHostConfig())
                .withUlimits(List.of(new Ulimit("nofile", 65536L, 65536L))));
        waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow&timeout=1s")
                .forPort(9200));
    }

    /** Sets an {@code opensearch.yml} setting. */
    OpenSearchNode withSetting(String key, String value) {
        return withEnv(key, value);
    }

    /** Trusts Releval's test certificate, through the JVM's default truststore. */
    OpenSearchNode withTrustedCertificate(TlsCertificate certificate) {
        var path = "/usr/share/opensearch/config/releval-truststore.p12";
        withCopyToContainer(Transferable.of(certificate.trustStore(), 0644), path);
        javaOptions.add("-Djavax.net.ssl.trustStore=" + path);
        javaOptions.add("-Djavax.net.ssl.trustStorePassword=" + TlsCertificate.TRUSTSTORE_PASSWORD);
        return self();
    }

    /**
     * Enables the Security plugin with its demo configuration, and joins a cluster of the given nodes. The node
     * is ready once the whole cluster has formed.
     */
    OpenSearchNode withSecurityInCluster(String clusterName, List<String> nodeNames) {
        secured = true;
        getEnvMap().remove("discovery.type");
        getEnvMap().remove("DISABLE_SECURITY_PLUGIN");
        getEnvMap().remove("DISABLE_INSTALL_DEMO_CONFIG");
        withEnv("OPENSEARCH_INITIAL_ADMIN_PASSWORD", ADMIN_PASSWORD);
        withEnv("cluster.name", clusterName);
        withEnv("discovery.seed_hosts", String.join(",", nodeNames));
        withEnv("cluster.initial_cluster_manager_nodes", nodeNames.getFirst());
        return waitingFor(Wait.forHttps("/_cluster/health?wait_for_nodes=" + nodeNames.size() + "&timeout=1s")
                .forPort(9200)
                .allowInsecure()
                .withBasicCredentials("admin", ADMIN_PASSWORD));
    }

    @Override
    protected void configure() {
        withEnv("OPENSEARCH_JAVA_OPTS", String.join(" ", javaOptions));
        // Set as the node starts, because a wait strategy given to waitingFor replaces the timeout set before it.
        withStartupTimeout(RelevalStack.STARTUP_TIMEOUT);
    }

    /** A client with the administrator's credentials, when the Security plugin is enabled. */
    OpenSearchClient client() {
        return secured ? client("admin", ADMIN_PASSWORD) : new OpenSearchClient(uri());
    }

    OpenSearchClient client(String user, String password) {
        return new OpenSearchClient(uri(), user, password);
    }

    private URI uri() {
        return URI.create((secured ? "https" : "http") + "://" + getHost() + ":" + getMappedPort(9200));
    }

    @Override
    protected void containerIsStopping(InspectContainerResponse containerInfo) {
        RelevalStack.Logs.save(this, "opensearch-" + name);
    }
}
