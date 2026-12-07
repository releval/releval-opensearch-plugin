/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch.it;

/**
 * The {@code products} index that the tests search. Sorted by {@code rank}, the documents are {@code doc-b},
 * {@code doc-a}, then {@code doc-c}. Only {@code doc-a} and {@code doc-b} match "winter".
 */
final class Products {
    static final String INDEX = "products";

    static void create(OpenSearchClient client, int shards) {
        client.put("/" + INDEX, """
                        {
                          "settings": {"number_of_shards": %d, "number_of_replicas": 0},
                          "mappings": {
                            "properties": {
                              "title": {"type": "text"},
                              "sku": {"type": "keyword"},
                              "rank": {"type": "integer"}
                            }
                          }
                        }
                        """.formatted(shards)).successful();
        client.post("/_bulk?refresh=true", """
                        {"index": {"_index": "products", "_id": "doc-a"}}
                        {"title": "winter coat", "sku": "sku-a", "rank": 2}
                        {"index": {"_index": "products", "_id": "doc-b"}}
                        {"title": "winter coat", "sku": "sku-b", "rank": 1}
                        {"index": {"_index": "products", "_id": "doc-c"}}
                        {"title": "summer jacket", "sku": "sku-c", "rank": 3}
                        """).successful();
    }

    private Products() {}
}
