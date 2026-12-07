/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static co.releval.opensearch.Searches.hit;
import static co.releval.opensearch.Searches.hitWithField;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.opensearch.core.common.bytes.BytesArray;
import org.opensearch.search.SearchHit;

class QueryCaptureTests {
    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");

    @Test
    void fillsInCorrelationIdsAndTheRequestTime() throws IOException {
        var capture = QueryCapture.from(Searches.releval("{\"user_query\":\"coats\",\"query_id\":\"\"}"), NOW);

        assertThat(capture.queryId()).isNotBlank();
        assertThat(capture.queryResponseId()).isNotBlank().isNotEqualTo(capture.queryId());
        assertThat(capture.timestamp()).isEqualTo(NOW);
        assertThat(capture.queryAttributes()).isEmpty();
    }

    @Test
    void keepsSuppliedValuesAndNormalizesTheTimestampToUtc() throws IOException {
        var capture = QueryCapture.from(Searches.releval("""
                        {"user_query":"q","query_id":"q1","query_response_id":"r1","application":"catalog",
                         "timestamp":"2026-12-07T10:00:00+10:00"}
                        """), Instant.EPOCH);

        assertThat(capture.queryId()).isEqualTo("q1");
        assertThat(capture.queryResponseId()).isEqualTo("r1");
        assertThat(capture.application()).isEqualTo("catalog");
        assertThat(capture.timestamp()).isEqualTo(NOW);
    }

    @Test
    void leavesTheApplicationOutUnlessTheSearchSendsOne() throws IOException {
        assertThat(QueryCapture.from(Searches.releval("{\"user_query\":\"q\"}"), NOW)
                        .application())
                .isNull();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
                    {}                                                 | user_query
                    {"user_query":"  "}                                | user_query
                    {"user_query":"q","timestamp":"not-a-date"}        | timestamp
                    {"user_query":"q","timestamp":"2026-12-07T10:00"}  | timestamp
                    """)
    void rejectsInvalidRequests(String releval, String field) throws IOException {
        var parameters = Searches.releval(releval);

        assertThatThrownBy(() -> QueryCapture.from(parameters, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("[ext.releval." + field + "]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"query_id", "application", "client_id", "object_id_field"})
    void limitsIdentifiersToReleval(String field) throws IOException {
        var parameters = Searches.releval("{\"user_query\":\"q\",\"" + field + "\":\"" + "x".repeat(101) + "\"}");

        assertThatThrownBy(() -> QueryCapture.from(parameters, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 100 characters");
    }

    @Test
    void recordsTheQueryBodyWithoutTheCaptureExtension() throws IOException {
        var source = Searches.source("""
                {"size":2,"ext":{"releval":{"user_query":"q","query_attributes":{"query":"supplied","cohort":2}}}}
                """);
        var request = ((RelevalExtension) source.ext().getFirst()).parameters();

        var capture = QueryCapture.from(request, NOW).withQueryBody(source);

        assertThat(capture.queryAttributes()).containsEntry("cohort", 2).containsEntry("query", "{\"size\":2}");
        assertThat(source.ext()).as("the live request is unchanged").hasSize(1);
    }

    @Test
    void usesDocumentIdsByDefault() {
        var hit = hit("doc-1", "{\"sku\":\"sku-1\"}");

        assertThat(QueryCapture.objectId(hit, null)).isEqualTo("doc-1");
        assertThat(QueryCapture.objectId(hit, "")).isEqualTo("doc-1");
        assertThat(QueryCapture.objectId(hit, "_id")).isEqualTo("doc-1");
    }

    @Test
    void readsCustomIdsFromReturnedFieldsBeforeTheSource() {
        var hit = hitWithField("doc-1", "sku", "field-sku");
        hit.sourceRef(new BytesArray("{\"sku\":\"source-sku\",\"product\":{\"id\":42}}"));

        assertThat(QueryCapture.objectId(hit, "sku")).isEqualTo("field-sku");
        assertThat(QueryCapture.objectId(hit, "product.id")).isEqualTo("42");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "many", "product", "empty", "product.missing"})
    void rejectsMissingOrAmbiguousCustomIds(String field) {
        var hit = hit("doc-1", "{\"many\":[1,2],\"product\":{\"id\":1},\"empty\":\"\"}");

        assertThatThrownBy(() -> QueryCapture.objectId(hit, field)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMultiValuedReturnedFieldsAndHitsWithoutSource() {
        assertThatThrownBy(() -> QueryCapture.objectId(hitWithField("doc-1", "sku", "a", "b"), "sku"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QueryCapture.objectId(hit("doc-1"), "sku"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void listsHitIdsInResultOrder() throws IOException {
        var capture = QueryCapture.from(Searches.releval("{\"user_query\":\"q\",\"object_id_field\":\"sku\"}"), NOW);
        SearchHit[] hits = {hit("doc-2", "{\"sku\":\"sku-2\"}"), hit("doc-1", "{\"sku\":\"sku-1\"}")};

        assertThat(capture.hitIds(Searches.response(hits).getHits())).containsExactly("sku-2", "sku-1");
    }
}
