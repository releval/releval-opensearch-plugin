/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.util.Map;
import org.opensearch.common.xcontent.json.JsonXContent;
import org.opensearch.core.common.bytes.BytesReference;
import org.opensearch.core.xcontent.DeprecationHandler;
import org.opensearch.core.xcontent.NamedXContentRegistry;
import org.opensearch.core.xcontent.ToXContent;

/** JSON conversions using OpenSearch's XContent, so the plugin needs no JSON library of its own. */
final class Json {
    static Map<String, Object> parse(String json) throws IOException {
        try (var parser = JsonXContent.jsonXContent.createParser(
                NamedXContentRegistry.EMPTY, DeprecationHandler.THROW_UNSUPPORTED_OPERATION, json)) {
            return parser.mapOrdered();
        }
    }

    static String toString(ToXContent value) throws IOException {
        try (var builder = JsonXContent.contentBuilder()) {
            value.toXContent(builder, ToXContent.EMPTY_PARAMS);
            return BytesReference.bytes(builder).utf8ToString();
        }
    }

    private Json() {}
}
