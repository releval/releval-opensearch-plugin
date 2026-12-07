/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch.it;

import static co.releval.opensearch.it.Products.INDEX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** What a single node captures, and what it leaves alone, over the default HTTP JSON transport. */
@ExtendWith(RelevalStackExtension.class)
class CaptureIT {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static OpenSearchNode node;
    private static OpenSearchClient client;
    private final RelevalStack releval;

    CaptureIT(RelevalStack releval) {
        this.releval = releval;
    }

    @BeforeAll
    static void startNode(RelevalStack releval) {
        node = new OpenSearchNode("capture", releval).withSetting("releval.url", RelevalStack.HTTP_URL);
        node.start();
        client = node.client();
        Products.create(client, 1);
    }

    @AfterAll
    static void stopNode() {
        if (node != null) {
            node.stop();
        }
    }

    @BeforeEach
    void deleteQueries() {
        releval.deleteQueries();
    }

    /** Sets a persistent cluster setting, or removes it when {@code value} is {@code null}. */
    private static void updateClusterSetting(String key, @Nullable Boolean value) {
        client.put("/_cluster/settings", """
                        {"persistent": {"%s": %s}}
                        """.formatted(key, value)).successful();
    }

    @Test
    void capturesGeneratedCorrelationIdsAndHitsInResultOrder() throws Exception {
        var response = client.search(INDEX, """
                {
                  "size": 3,
                  "query": {"match_all": {}},
                  "sort": [{"rank": "asc"}],
                  "ext": {
                    "releval": {
                      "user_query": "winter coat",
                      "application": "catalog",
                      "client_id": "browser-1",
                      "timestamp": "2026-01-02T03:04:05+02:00",
                      "query_attributes": {"experiment": {"cohort": "blue", "enabled": true, "weight": 2.5}}
                    }
                  }
                }
                """);

        var correlation = response.path("ext").path("releval");
        assertThat(correlation.path("query_id").asText()).isNotBlank();
        assertThat(correlation.path("query_response_id").asText()).isNotBlank();
        assertThat(response.at("/hits/hits/0/_id").asText()).isEqualTo("doc-b");
        assertThat(releval.capturedBefore(INDEX, client)).singleElement().satisfies(query -> {
            assertThat(query.queryId()).isEqualTo(correlation.path("query_id").asText());
            assertThat(query.queryResponseId())
                    .isEqualTo(correlation.path("query_response_id").asText());
            assertThat(query.userQuery()).isEqualTo("winter coat");
            assertThat(query.application()).isEqualTo("catalog");
            assertThat(query.clientId()).isEqualTo("browser-1");
            assertThat(query.timestamp()).isEqualTo("2026-01-02T01:04:05Z");
            assertThat(query.hitIds()).containsExactly("doc-b", "doc-a", "doc-c");
            assertThat(query.queryAttributes().path("experiment"))
                    .isEqualTo(JSON.readTree("{\"cohort\": \"blue\", \"enabled\": true, \"weight\": 2.5}"));
            assertThat(query.queryBody())
                    .as("the search body, without ext.releval")
                    .isEqualTo(JSON.readTree("""
                            {"size": 3, "query": {"match_all": {"boost": 1.0}}, "sort": [{"rank": {"order": "asc"}}]}
                            """));
        });
    }

    @Test
    void keepsSuppliedCorrelationIdsAndCustomObjectIds() {
        var response = client.search(INDEX, """
                {
                  "query": {"match": {"title": "winter"}},
                  "sort": [{"rank": "asc"}],
                  "ext": {
                    "releval": {
                      "user_query": "winter",
                      "query_id": "supplied-query",
                      "query_response_id": "supplied-response",
                      "object_id_field": "sku"
                    }
                  }
                }
                """);

        assertThat(response.at("/ext/releval/query_id").asText()).isEqualTo("supplied-query");
        assertThat(response.at("/ext/releval/query_response_id").asText()).isEqualTo("supplied-response");
        assertThat(releval.capturedBefore(INDEX, client)).singleElement().satisfies(query -> {
            assertThat(query.queryId()).isEqualTo("supplied-query");
            assertThat(query.queryResponseId()).isEqualTo("supplied-response");
            assertThat(query.application())
                    .as("an application the search didn't send")
                    .isEmpty();
            assertThat(query.objectIdField()).isEqualTo("sku");
            assertThat(query.hitIds()).containsExactly("sku-b", "sku-a");
        });
    }

    @Test
    void capturesSearchesWithoutResults() {
        var response = client.search(INDEX, """
                {"query": {"match_none": {}}, "ext": {"releval": {"user_query": "no results"}}}
                """);

        assertThat(response.at("/hits/total/value").asInt()).isZero();
        assertThat(releval.capturedBefore(INDEX, client)).singleElement().satisfies(query -> {
            assertThat(query.queryResponseId())
                    .isEqualTo(response.at("/ext/releval/query_response_id").asText());
            assertThat(query.userQuery()).isEqualTo("no results");
            assertThat(query.hitIds()).isEmpty();
        });
    }

    @Test
    void capturesEachMarkedSearchInAMultiSearchForItsOwnApplication() {
        var response = client.multiSearch("""
                {"index": "products"}
                {"query": {"match_all": {}}, "sort": [{"rank": "asc"}], "ext": {"releval": {"user_query": "first", "query_id": "shared", "application": "catalog"}}}
                {"index": "products"}
                {"query": {"match_none": {}}, "ext": {"releval": {"user_query": "second", "query_id": "shared", "application": "type-ahead"}}}
                {"index": "products"}
                {"query": {"match_all": {}}}
                """);

        var first = response.at("/responses/0/ext/releval");
        var second = response.at("/responses/1/ext/releval");
        assertThat(first.path("query_id").asText()).isEqualTo("shared");
        assertThat(second.path("query_id").asText()).isEqualTo("shared");
        assertThat(response.at("/responses/2").has("ext")).as("unmarked search").isFalse();
        assertThat(releval.capturedBefore(INDEX, client))
                .extracting(
                        CapturedQuery::queryResponseId,
                        CapturedQuery::userQuery,
                        CapturedQuery::application,
                        CapturedQuery::hitIds)
                .containsExactlyInAnyOrder(
                        tuple(
                                first.path("query_response_id").asText(),
                                "first",
                                "catalog",
                                List.of("doc-b", "doc-a", "doc-c")),
                        tuple(second.path("query_response_id").asText(), "second", "type-ahead", List.of()));
    }

    @Test
    void stopsAndResumesCapturingWithTheClusterSetting() {
        updateClusterSetting("releval.enabled", false);
        try {
            var response = client.search(INDEX, """
                    {"ext": {"releval": {"user_query": "while capture is disabled"}}}
                    """);

            assertThat(response.has("ext"))
                    .as("correlation IDs while capture is disabled")
                    .isFalse();
        } finally {
            updateClusterSetting("releval.enabled", null);
        }
        assertThat(releval.capturedBefore(INDEX, client)).isEmpty();
    }

    @Test
    void leavesTheQueryBodyOutWhenTheClusterSettingSaysSo() {
        updateClusterSetting("releval.capture_query_body", false);
        try {
            client.search(INDEX, """
                    {
                      "query": {"match_all": {}},
                      "ext": {"releval": {"user_query": "without its body", "query_attributes": {"cohort": "blue"}}}
                    }
                    """);

            assertThat(releval.capturedBefore(INDEX, client)).singleElement().satisfies(query -> {
                assertThat(query.queryAttributes().has("query")).isFalse();
                assertThat(query.queryAttributes().path("cohort").asText()).isEqualTo("blue");
            });
        } finally {
            updateClusterSetting("releval.capture_query_body", null);
        }
    }

    @Test
    void leavesUnmarkedSearchesAlone() {
        var response = client.search(INDEX, """
                {"query": {"match_all": {}}}
                """);

        assertThat(response.has("ext")).isFalse();
        assertThat(releval.capturedBefore(INDEX, client)).isEmpty();
    }

    @Test
    void rejectsInvalidCapturesAndSkipsFailedSearches() {
        var missingQuery = client.post("/" + INDEX + "/_search", """
                {"ext": {"releval": {}}}
                """);
        var unknownField = client.post("/" + INDEX + "/_search", """
                {"ext": {"releval": {"user_query": "winter", "unknown_field": true}}}
                """);
        var missingIndex = client.post("/missing-products/_search", """
                {"ext": {"releval": {"user_query": "missing index"}}}
                """);

        assertThat(missingQuery.status()).isEqualTo(400);
        assertThat(missingQuery.body().toString()).contains("user_query");
        assertThat(unknownField.status()).isEqualTo(400);
        assertThat(unknownField.body().toString()).contains("unknown_field");
        assertThat(missingIndex.status()).isEqualTo(404);
        assertThat(releval.capturedBefore(INDEX, client)).isEmpty();
    }

    @Test
    void returnsResultsButSkipsTheCaptureWhenACustomObjectIdIsMissing() {
        var response = client.search(INDEX, """
                {"ext": {"releval": {"user_query": "missing id", "object_id_field": "nonexistent"}}}
                """);

        assertThat(response.at("/hits/total/value").asInt()).isEqualTo(3);
        assertThat(response.at("/ext/releval/query_response_id").asText()).isNotBlank();
        assertThat(releval.capturedBefore(INDEX, client)).isEmpty();
    }

    @Test
    void searchesDoNotWaitForAnUnresponsiveReleval() {
        releval.pause();
        try {
            long started = System.nanoTime();
            var response = client.search(INDEX, """
                    {"ext": {"releval": {"user_query": "while releval is unresponsive"}}}
                    """);

            // Delivery would take the 5 second request timeout if searches waited for it.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
            assertThat(response.at("/ext/releval/query_response_id").asText()).isNotBlank();
        } finally {
            releval.unpause();
        }
        assertThat(releval.capturedBefore(INDEX, client))
                .as("captures delivered once Releval responds again")
                .allSatisfy(query -> assertThat(query.userQuery()).isEqualTo("while releval is unresponsive"));
    }
}
