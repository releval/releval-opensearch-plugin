/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.releval.opensearch.CaptureSender.Limits;
import co.releval.opensearch.RelevalSettings.Transport;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.opensearch.common.settings.MockSecureSettings;
import org.opensearch.common.settings.Setting;
import org.opensearch.common.settings.Settings;

class RelevalSettingsTests {
    @Test
    void makesOnlyWhatToCaptureDynamic() {
        assertThat(RelevalSettings.all().stream().filter(Setting::isDynamic).map(Setting::getKey))
                .containsExactlyInAnyOrder("releval.enabled", "releval.capture_query_body");
    }

    @Test
    void defaultsToTheHttpTransport() {
        assertThat(RelevalSettings.TRANSPORT.get(Settings.EMPTY)).isEqualTo(Transport.HTTP);
        assertThat(RelevalSettings.TRANSPORT.get(settings("releval.transport", "grpc")))
                .isEqualTo(Transport.GRPC);
    }

    @Test
    void rejectsUnknownTransports() {
        assertThatThrownBy(() -> RelevalSettings.TRANSPORT.get(settings("releval.transport", "GRPC")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("[releval.transport] must be [http] or [grpc], but was [GRPC]");
    }

    @Test
    void endsTheBaseUrlWithASlashSoApiPathsKeepItsPrefix() {
        assertThat(RelevalSettings.baseUri(settings("releval.url", "https://releval.example/tenant")))
                .isEqualTo(URI.create("https://releval.example/tenant/"));
    }

    @Test
    void usesTheBaseUrlForGrpcUnlessGrpcHasItsOwn() {
        assertThat(RelevalSettings.grpcUri(settings("releval.url", "https://releval.example:7443")))
                .isEqualTo(URI.create("https://releval.example:7443/"));

        var separate = Settings.builder()
                .put("releval.url", "https://releval.example/tenant/")
                .put("releval.grpc.url", "https://grpc.example:8443")
                .build();
        assertThat(RelevalSettings.grpcUri(separate)).isEqualTo(URI.create("https://grpc.example:8443/"));
    }

    @Test
    void rejectsGrpcThroughAPathPrefix() {
        assertThatThrownBy(() -> RelevalSettings.grpcUri(settings("releval.url", "https://releval.example/tenant/")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("releval.grpc.url");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "releval.example",
                "ftp://releval.example",
                "http://user:secret@releval.example",
                "https://releval.example/?query=1",
                "https://releval.example/#fragment",
                "https://releval.example:0",
                "https://releval.example:65536",
                "https://releval example"
            })
    void rejectsInvalidUrls(String url) {
        assertThatThrownBy(() -> RelevalSettings.baseUri(settings("releval.url", url)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("[releval.url]");
        assertThatThrownBy(() -> RelevalSettings.grpcUri(settings("releval.grpc.url", url)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsSizesAndTimeoutsWithUnits() {
        var settings = Settings.builder()
                .put("releval.workers", 4)
                .put("releval.queue_size", 50)
                .put("releval.queue_bytes", "8mb")
                .put("releval.max_record_bytes", "64kb")
                .put("releval.connect_timeout", "250ms")
                .put("releval.request_timeout", "2s")
                .build();

        assertThat(Limits.from(settings)).isEqualTo(new Limits(4, 50, 8 * 1024 * 1024, 64 * 1024));
        assertThat(RelevalSettings.connectTimeout(settings)).isEqualTo(Duration.ofMillis(250));
        assertThat(RelevalSettings.requestTimeout(settings)).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void allowsTheWholeRequestTimeoutToConnectByDefault() {
        assertThat(RelevalSettings.connectTimeout(Settings.EMPTY)).isEqualTo(Duration.ofSeconds(5));
        assertThat(RelevalSettings.connectTimeout(settings("releval.request_timeout", "8s")))
                .isEqualTo(Duration.ofSeconds(8));
    }

    @Test
    void requiresCredentialsFromTheKeystore() {
        assertThatThrownBy(() -> RelevalSettings.credentials(Settings.EMPTY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("releval.oauth.client_id");

        var keystore = new MockSecureSettings();
        keystore.setString("releval.oauth.client_id", "client");
        keystore.setString("releval.oauth.client_secret", "secret");
        var credentials = RelevalSettings.credentials(
                Settings.builder().setSecureSettings(keystore).build());

        assertThat(credentials.clientId()).isEqualTo("client");
        assertThat(credentials.clientSecret()).isEqualTo("secret");
        assertThat(credentials.toString()).doesNotContain("secret");
    }

    private static Settings settings(String key, String value) {
        return Settings.builder().put(key, value).build();
    }
}
