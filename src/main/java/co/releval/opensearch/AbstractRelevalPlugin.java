/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import org.opensearch.action.support.ActionFilter;
import org.opensearch.common.settings.ClusterSettings;
import org.opensearch.common.settings.Setting;
import org.opensearch.common.settings.Settings;
import org.opensearch.plugins.ActionPlugin;
import org.opensearch.plugins.Plugin;
import org.opensearch.plugins.SearchPlugin;

/**
 * Captures searches marked with {@code ext.releval}, and their ordered result IDs, in Releval.
 *
 * <p>A node with {@code releval.url} connects to Releval, and captures searches while the dynamic
 * {@code releval.enabled} setting is true. The extension is always registered, so marked searches succeed on every
 * node. Each OpenSearch build's {@code RelevalPlugin} adds the parts of the plugin API that differ between versions.
 */
public abstract class AbstractRelevalPlugin extends Plugin implements ActionPlugin, SearchPlugin {
    private static final Logger LOG = LogManager.getLogger(AbstractRelevalPlugin.class);

    /** {@code null} when the node isn't connected to Releval. */
    private final @Nullable CaptureSender sender;

    /** {@code null} when the node isn't connected to Releval. */
    private final @Nullable CaptureFilter filter;

    /**
     * Creates the plugin with the node's settings.
     *
     * @param settings the node's settings, including its keystore
     * @throws IllegalArgumentException if the node has an invalid URL or no credentials for Releval, or has capture
     *     enabled without a URL
     */
    protected AbstractRelevalPlugin(Settings settings) {
        if (RelevalSettings.URL.get(settings).isEmpty()) {
            if (RelevalSettings.ENABLED.get(settings)) {
                throw new IllegalArgumentException("[releval.enabled] needs [releval.url]");
            }
            sender = null;
            filter = null;
        } else {
            var client = RelevalClient.create(settings, RelevalSettings.credentials(settings));
            sender = CaptureSender.start(settings, client);
            filter = new CaptureFilter(settings, sender, client::newRequest);
        }
    }

    /**
     * Follows changes to the dynamic settings, which are usually persistent cluster settings.
     *
     * @param clusterSettings the node's cluster settings, from its {@code ClusterService}
     */
    protected void listenForSettingUpdates(ClusterSettings clusterSettings) {
        if (filter != null) {
            filter.listenTo(clusterSettings);
        } else {
            clusterSettings.addSettingsUpdateConsumer(RelevalSettings.ENABLED, enabled -> {
                if (enabled) {
                    LOG.warn("Releval capture is enabled, but this node has no [releval.url], so it won't capture "
                            + "the searches it coordinates");
                }
            });
        }
    }

    @Override
    public List<Setting<?>> getSettings() {
        return RelevalSettings.all();
    }

    @Override
    public List<ActionFilter> getActionFilters() {
        return filter == null ? List.of() : List.of(new RelevalActionFilter(filter));
    }

    @Override
    public List<SearchExtSpec<?>> getSearchExts() {
        return List.of(new SearchExtSpec<>(RelevalExtension.NAME, RelevalExtension::new, RelevalExtension::parse));
    }

    @Override
    public void close() throws IOException {
        if (sender != null) {
            sender.close();
        }
    }
}
