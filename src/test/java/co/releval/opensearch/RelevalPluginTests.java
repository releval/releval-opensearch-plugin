/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.opensearch.common.settings.MockSecureSettings;
import org.opensearch.common.settings.Settings;

class RelevalPluginTests {
    @Test
    void acceptsMarkedSearchesWithoutConnectingToReleval() throws IOException {
        try (var plugin = new RelevalPlugin(Settings.EMPTY)) {
            assertThat(plugin.getSearchExts()).hasSize(1);
            assertThat(plugin.getActionFilters()).isEmpty();
        }
    }

    @Test
    void connectsWithAUrlAndCredentials() throws IOException {
        var keystore = new MockSecureSettings();
        keystore.setString("releval.oauth.client_id", "client");
        keystore.setString("releval.oauth.client_secret", "secret");
        var settings = Settings.builder()
                .put("releval.url", "https://releval.example")
                .setSecureSettings(keystore)
                .build();

        try (var plugin = new RelevalPlugin(settings)) {
            assertThat(plugin.getActionFilters()).hasSize(1);
        }
    }

    @Test
    void needsCredentialsToConnect() {
        var settings =
                Settings.builder().put("releval.url", "https://releval.example").build();

        assertThatThrownBy(() -> new RelevalPlugin(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("keystore");
    }

    @Test
    void refusesToEnableCaptureWithoutAUrl() {
        var settings = Settings.builder().put("releval.enabled", true).build();

        assertThatThrownBy(() -> new RelevalPlugin(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("[releval.enabled] needs [releval.url]");
    }
}
