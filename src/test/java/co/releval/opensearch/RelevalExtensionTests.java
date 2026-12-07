/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.releval.opensearch.RelevalExtension.Parameters;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.opensearch.common.io.stream.BytesStreamOutput;

class RelevalExtensionTests {
    @Test
    void parsesEveryField() throws IOException {
        var parameters = Searches.releval("""
                {"user_query":"coats","query_id":"q1","query_response_id":"r1","application":"catalog",
                 "client_id":"browser-1","object_id_field":"sku","timestamp":"2026-12-07T10:00:00+10:00",
                 "query_attributes":{"cohort":2,"tags":["a",null],"nested":{"on":true}}}
                """);

        assertThat(parameters)
                .isEqualTo(new Parameters(
                        "coats",
                        "q1",
                        "r1",
                        "catalog",
                        "browser-1",
                        "sku",
                        "2026-12-07T10:00:00+10:00",
                        Map.of("cohort", 2, "tags", Arrays.asList("a", null), "nested", Map.of("on", true))));
    }

    @Test
    void acceptsNullForOptionalFields() throws IOException {
        var parameters = Searches.releval("{\"user_query\":\"q\",\"client_id\":null,\"query_attributes\":null}");

        assertThat(parameters).isEqualTo(new Parameters("q", null, null, null, null, null, null, null));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
                    {"unknown":true}                                | unknown field [unknown]
                    {"user_query":123}                              | user_query
                    {"user_query":["q"]}                            | user_query
                    {"user_query":"q","timestamp":1}                | timestamp
                    {"user_query":"q","query_attributes":[]}        | query_attributes
                    {"user_query":"q","query_attributes":"cohort"}  | query_attributes
                    """)
    void rejectsUnknownFieldsAndWrongTypes(String releval, String message) {
        assertThatThrownBy(() -> Searches.releval(releval)).hasMessageContaining(message);
    }

    @Test
    void survivesTheTransportLayer() throws IOException {
        var attributes = new LinkedHashMap<String, Object>();
        attributes.put("experiment", Map.of("cohort", "blue", "weights", Arrays.asList(1, 2.5, null)));
        attributes.put("missing", null);
        var original = new RelevalExtension(
                new Parameters("coats", "q1", null, "catalog", null, "sku", "2026-12-07T00:00:00Z", attributes));

        assertThat(roundTrip(original)).isEqualTo(original);
        assertThat(roundTrip(RelevalExtension.correlation("q1", "r1")))
                .isEqualTo(RelevalExtension.correlation("q1", "r1"));
    }

    @Test
    void rendersCorrelationIdsInResponses() throws IOException {
        var json = Json.toString((builder, params) -> {
            builder.startObject();
            RelevalExtension.correlation("q1", "r1").toXContent(builder, params);
            return builder.endObject();
        });

        assertThat(Json.parse(json)).isEqualTo(Map.of("releval", Map.of("query_id", "q1", "query_response_id", "r1")));
    }

    private static RelevalExtension roundTrip(RelevalExtension extension) throws IOException {
        try (var out = new BytesStreamOutput()) {
            extension.writeTo(out);
            return new RelevalExtension(out.bytes().streamInput());
        }
    }
}
