/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch.it;

import static co.releval.opensearch.it.Products.INDEX;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Locale;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Every transport, with and without TLS, delivers a capture to Releval without losing anything. */
@ExtendWith(RelevalStackExtension.class)
class TransportIT {
    private static final ObjectMapper JSON = new ObjectMapper();

    enum Transport {
        HTTP {
            @Override
            OpenSearchNode configure(OpenSearchNode node, RelevalStack releval) {
                return node.withSetting("releval.url", RelevalStack.HTTP_URL);
            }
        },
        GRPC {
            @Override
            OpenSearchNode configure(OpenSearchNode node, RelevalStack releval) {
                return node.withSetting("releval.url", RelevalStack.HTTP_URL)
                        .withSetting("releval.transport", "grpc")
                        .withSetting("releval.grpc.url", RelevalStack.GRPC_URL);
            }
        },
        HTTPS {
            @Override
            OpenSearchNode configure(OpenSearchNode node, RelevalStack releval) {
                return node.withSetting("releval.url", RelevalStack.TLS_URL).withTrustedCertificate(releval.tls());
            }
        },
        GRPC_TLS {
            @Override
            OpenSearchNode configure(OpenSearchNode node, RelevalStack releval) {
                return node.withSetting("releval.url", RelevalStack.TLS_URL)
                        .withSetting("releval.transport", "grpc")
                        .withTrustedCertificate(releval.tls());
            }
        };

        abstract OpenSearchNode configure(OpenSearchNode node, RelevalStack releval);
    }

    private final RelevalStack releval;

    TransportIT(RelevalStack releval) {
        this.releval = releval;
    }

    @BeforeEach
    void deleteQueries() {
        releval.deleteQueries();
    }

    @ParameterizedTest
    @EnumSource(Transport.class)
    void deliversEveryFieldOfACapture(Transport transport) throws Exception {
        try (var node = transport.configure(
                new OpenSearchNode("transport-" + transport.name().toLowerCase(Locale.ROOT), releval), releval)) {
            node.start();
            var client = node.client();
            Products.create(client, 1);

            var detailed = client.search(INDEX, """
                    {
                      "query": {"match": {"title": "winter"}},
                      "sort": [{"rank": "asc"}],
                      "ext": {
                        "releval": {
                          "user_query": "café winter coat ☕",
                          "query_id": "detailed",
                          "application": "catalog",
                          "client_id": "browser-1",
                          "object_id_field": "sku",
                          "timestamp": "2026-01-02T03:04:05+02:00",
                          "query_attributes": {
                            "experiment": {"cohort": "blue", "enabled": true, "weight": 2.5, "tags": ["雪", "sale"]}
                          }
                        }
                      }
                    }
                    """);
            var minimal = client.search(INDEX, """
                    {"query": {"match_none": {}}, "ext": {"releval": {"user_query": "nothing", "query_id": "minimal"}}}
                    """);

            var captured = releval.capturedBefore(INDEX, client);

            assertThat(captured).hasSize(2);
            assertThat(captured)
                    .filteredOn(query -> query.queryId().equals("detailed"))
                    .singleElement()
                    .satisfies(query -> {
                        assertThat(query.queryResponseId())
                                .isEqualTo(detailed.at("/ext/releval/query_response_id")
                                        .asText());
                        assertThat(query.userQuery()).isEqualTo("café winter coat ☕");
                        assertThat(query.application()).isEqualTo("catalog");
                        assertThat(query.clientId()).isEqualTo("browser-1");
                        assertThat(query.objectIdField()).isEqualTo("sku");
                        assertThat(query.timestamp()).isEqualTo("2026-01-02T01:04:05Z");
                        assertThat(query.hitIds()).containsExactly("sku-b", "sku-a");
                        assertThat(query.queryAttributes().path("experiment")).isEqualTo(JSON.readTree("""
                                {"cohort": "blue", "enabled": true, "weight": 2.5, "tags": ["雪", "sale"]}
                                """));
                        assertThat(query.queryBody().path("query").has("match")).isTrue();
                    });
            assertThat(captured)
                    .filteredOn(query -> query.queryId().equals("minimal"))
                    .singleElement()
                    .satisfies(query -> {
                        assertThat(query.queryResponseId())
                                .isEqualTo(minimal.at("/ext/releval/query_response_id")
                                        .asText());
                        assertThat(query.userQuery()).isEqualTo("nothing");
                        assertThat(query.hitIds()).isEmpty();
                    });
        }
    }
}
