/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static org.opensearch.common.settings.Setting.Property.Dynamic;
import static org.opensearch.common.settings.Setting.Property.NodeScope;

import co.releval.opensearch.OAuthTokenProvider.Credentials;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.opensearch.common.settings.SecureSetting;
import org.opensearch.common.settings.Setting;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.unit.TimeValue;
import org.opensearch.core.common.settings.SecureString;
import org.opensearch.core.common.unit.ByteSizeUnit;
import org.opensearch.core.common.unit.ByteSizeValue;

/**
 * The plugin's settings. {@link #ENABLED} and {@link #CAPTURE_QUERY_BODY} are dynamic; the rest need a restart.
 */
final class RelevalSettings {
    /** The API used to deliver captured queries. OAuth always uses HTTP. */
    enum Transport {
        HTTP,
        GRPC;

        static Transport parse(String value) {
            return switch (value) {
                case "http" -> HTTP;
                case "grpc" -> GRPC;
                default ->
                    throw new IllegalArgumentException(
                            "[releval.transport] must be [http] or [grpc], but was [" + value + "]");
            };
        }

        @Override
        public String toString() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    // What to capture: dynamic, and usually set for the whole cluster with the cluster settings API.
    static final Setting<Boolean> ENABLED = Setting.boolSetting("releval.enabled", false, NodeScope, Dynamic);
    static final Setting<Boolean> CAPTURE_QUERY_BODY =
            Setting.boolSetting("releval.capture_query_body", true, NodeScope, Dynamic);

    // How each node reaches Releval, and the resources it uses: node settings that need a restart.
    static final Setting<String> URL = Setting.simpleString("releval.url", NodeScope);
    static final Setting<Transport> TRANSPORT =
            new Setting<>("releval.transport", Transport.HTTP.toString(), Transport::parse, NodeScope);
    static final Setting<String> GRPC_URL = Setting.simpleString("releval.grpc.url", NodeScope);
    static final Setting<Integer> WORKERS = Setting.intSetting("releval.workers", 2, 1, 32, NodeScope);
    static final Setting<Integer> QUEUE_SIZE = Setting.intSetting("releval.queue_size", 1000, 1, NodeScope);
    static final Setting<ByteSizeValue> QUEUE_BYTES = Setting.byteSizeSetting(
            "releval.queue_bytes",
            new ByteSizeValue(16, ByteSizeUnit.MB),
            new ByteSizeValue(1, ByteSizeUnit.BYTES),
            new ByteSizeValue(1, ByteSizeUnit.GB),
            NodeScope);
    static final Setting<ByteSizeValue> MAX_RECORD_BYTES = Setting.byteSizeSetting(
            "releval.max_record_bytes",
            new ByteSizeValue(1, ByteSizeUnit.MB),
            new ByteSizeValue(1, ByteSizeUnit.BYTES),
            new ByteSizeValue(1, ByteSizeUnit.GB),
            NodeScope);
    static final Setting<TimeValue> REQUEST_TIMEOUT = Setting.timeSetting(
            "releval.request_timeout", TimeValue.timeValueSeconds(5), TimeValue.timeValueMillis(1), NodeScope);
    // Connecting includes the TLS handshake, which can take seconds on a busy node's first connection, so by
    // default only the request timeout applies.
    static final Setting<TimeValue> CONNECT_TIMEOUT =
            Setting.timeSetting("releval.connect_timeout", REQUEST_TIMEOUT, TimeValue.timeValueMillis(1), NodeScope);
    static final Setting<SecureString> CLIENT_ID = SecureSetting.secureString("releval.oauth.client_id", null);
    static final Setting<SecureString> CLIENT_SECRET = SecureSetting.secureString("releval.oauth.client_secret", null);

    static List<Setting<?>> all() {
        return List.of(
                ENABLED,
                CAPTURE_QUERY_BODY,
                URL,
                TRANSPORT,
                GRPC_URL,
                WORKERS,
                QUEUE_SIZE,
                QUEUE_BYTES,
                MAX_RECORD_BYTES,
                REQUEST_TIMEOUT,
                CONNECT_TIMEOUT,
                CLIENT_ID,
                CLIENT_SECRET);
    }

    /** The Releval base URL, always ending in {@code /} so API paths resolve beneath any path prefix. */
    static URI baseUri(Settings settings) {
        return httpUri(URL.get(settings), URL.getKey());
    }

    /** The gRPC endpoint: {@code releval.grpc.url} if set, otherwise the base URL. */
    static URI grpcUri(Settings settings) {
        String configured = GRPC_URL.get(settings);
        URI uri = configured.isEmpty() ? baseUri(settings) : httpUri(configured, GRPC_URL.getKey());
        if (!uri.getRawPath().equals("/")) {
            throw new IllegalArgumentException(
                    "gRPC needs an endpoint without a path prefix; set [releval.grpc.url] to one");
        }
        return uri;
    }

    static Duration connectTimeout(Settings settings) {
        return Duration.ofMillis(CONNECT_TIMEOUT.get(settings).millis());
    }

    static Duration requestTimeout(Settings settings) {
        return Duration.ofMillis(REQUEST_TIMEOUT.get(settings).millis());
    }

    /** The App Client credentials from the keystore, which capture requires. */
    static Credentials credentials(Settings settings) {
        try (SecureString clientId = CLIENT_ID.get(settings);
                SecureString clientSecret = CLIENT_SECRET.get(settings)) {
            if (clientId == null || clientId.length() == 0 || clientSecret == null || clientSecret.length() == 0) {
                throw new IllegalArgumentException("Releval capture needs [" + CLIENT_ID.getKey() + "] and ["
                        + CLIENT_SECRET.getKey() + "] in the OpenSearch keystore");
            }
            return new Credentials(clientId.toString(), clientSecret.toString());
        }
    }

    private static URI httpUri(String value, String setting) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw invalidUrl(setting);
        }
        if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null
                || uri.getPort() == 0
                || uri.getPort() > 65535) {
            throw invalidUrl(setting);
        }
        String base = uri.toString();
        return URI.create(base.endsWith("/") ? base : base + "/");
    }

    private static IllegalArgumentException invalidUrl(String setting) {
        return new IllegalArgumentException(
                "[" + setting + "] must be an http or https URL without credentials, query or fragment");
    }

    private RelevalSettings() {}
}
