/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch.it;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.stream.StreamSupport;

/**
 * A query as Releval recorded it in ClickHouse. Absent text fields are empty strings, and the timestamp is in
 * whole seconds.
 */
record CapturedQuery(
        String queryId,
        String queryResponseId,
        String userQuery,
        String application,
        String clientId,
        String objectIdField,
        List<String> hitIds,
        JsonNode queryAttributes,
        String timestamp) {

    private static final ObjectMapper JSON = new ObjectMapper();

    static CapturedQuery from(JsonNode row) {
        return new CapturedQuery(
                row.get("query_id").asText(),
                row.get("query_response_id").asText(),
                row.get("user_query").asText(),
                row.get("application").asText(),
                row.get("client_id").asText(),
                row.get("object_id_field").asText(),
                StreamSupport.stream(row.get("query_response_hit_ids").spliterator(), false)
                        .map(JsonNode::asText)
                        .toList(),
                parse(row.get("query_attributes").asText()),
                row.get("timestamp").asText());
    }

    /** The search body the plugin recorded, without {@code ext.releval}. */
    JsonNode queryBody() {
        return parse(queryAttributes.path("query").asText());
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
