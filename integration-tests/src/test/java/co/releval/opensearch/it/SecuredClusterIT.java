/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch.it;

import static co.releval.opensearch.it.Products.INDEX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.lifecycle.Startables;

/**
 * A two-node cluster with the Security plugin enabled, as in production. Both nodes share one App Client, one
 * delivers over HTTP and the other over gRPC, and searches come from a user who may only search.
 */
@ExtendWith(RelevalStackExtension.class)
class SecuredClusterIT {
    private static final String SEARCH_USER = "releval-search";
    private static final String SEARCH_PASSWORD = "Search-Only-User-9!";
    private static final List<String> NODES = List.of("secured-1", "secured-2");

    private static OpenSearchNode first;
    private static OpenSearchNode second;

    @BeforeAll
    static void startCluster(RelevalStack releval) {
        releval.deleteQueries();
        // The nodes deliver over different transports, so both run alongside the Security plugin.
        first = node(NODES.get(0), releval);
        second = node(NODES.get(1), releval)
                .withSetting("releval.transport", "grpc")
                .withSetting("releval.grpc.url", RelevalStack.GRPC_URL);
        Startables.deepStart(first, second).join();

        var admin = first.client();
        // Two primary shards, one on each node, so every search also reaches the other node.
        Products.create(admin, 2);
        admin.put("/_plugins/_security/api/roles/releval_search", """
                        {
                          "cluster_permissions": ["indices:data/read/msearch"],
                          "index_permissions": [{"index_patterns": ["products"], "allowed_actions": ["read"]}]
                        }
                        """).successful();
        admin.put("/_plugins/_security/api/internalusers/" + SEARCH_USER, """
                        {"password": "%s"}
                        """.formatted(SEARCH_PASSWORD))
                .successful();
        admin.put("/_plugins/_security/api/rolesmapping/releval_search", """
                        {"users": ["%s"]}
                        """.formatted(SEARCH_USER))
                .successful();
    }

    private static OpenSearchNode node(String name, RelevalStack releval) {
        return new OpenSearchNode(name, releval)
                .withSecurityInCluster("secured", NODES)
                .withSetting("releval.url", RelevalStack.HTTP_URL);
    }

    @AfterAll
    static void stopCluster() {
        for (var node : new OpenSearchNode[] {second, first}) {
            if (node != null) {
                node.stop();
            }
        }
    }

    @Test
    void capturesSearchesFromEveryNodeForAUserWhoCanOnlySearch(RelevalStack releval) {
        var shards =
                first.client().get("/_cat/shards/" + INDEX + "?format=json").successful();
        assertThat(StreamSupport.stream(shards.spliterator(), false)
                        .map(shard -> shard.path("node").asText()))
                .as("nodes holding the index's shards")
                .containsExactlyInAnyOrderElementsOf(NODES);
        var searchers =
                List.of(first.client(SEARCH_USER, SEARCH_PASSWORD), second.client(SEARCH_USER, SEARCH_PASSWORD));

        for (int i = 0; i < searchers.size(); i++) {
            var response = searchers.get(i).search(INDEX, """
                    {
                      "query": {"match_all": {}},
                      "sort": [{"rank": "asc"}],
                      "ext": {"releval": {"user_query": "winter coat", "query_id": "%s"}}
                    }
                    """.formatted(NODES.get(i)));
            assertThat(response.at("/ext/releval/query_id").asText()).isEqualTo(NODES.get(i));
        }
        var multiSearch = searchers.get(1).multiSearch("""
                {"index": "products"}
                {"query": {"match_all": {}}, "sort": [{"rank": "asc"}], "ext": {"releval": {"user_query": "coats", "query_id": "shared", "object_id_field": "sku"}}}
                {"index": "products"}
                {"query": {"match_none": {}}, "ext": {"releval": {"user_query": "nothing", "query_id": "shared"}}}
                {"index": "products"}
                {"query": {"match_all": {}}}
                """);
        assertThat(multiSearch.at("/responses/2").has("ext")).isFalse();

        assertThat(releval.capturedBefore(INDEX, searchers.toArray(OpenSearchClient[]::new)))
                .extracting(CapturedQuery::queryId, CapturedQuery::userQuery, CapturedQuery::hitIds)
                .containsExactlyInAnyOrder(
                        tuple("secured-1", "winter coat", List.of("doc-b", "doc-a", "doc-c")),
                        tuple("secured-2", "winter coat", List.of("doc-b", "doc-a", "doc-c")),
                        tuple("shared", "coats", List.of("sku-b", "sku-a", "sku-c")),
                        tuple("shared", "nothing", List.of()));
    }
}
