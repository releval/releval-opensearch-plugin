/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.apache.lucene.search.TotalHits;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.search.ShardSearchFailure;
import org.opensearch.common.document.DocumentField;
import org.opensearch.common.xcontent.json.JsonXContent;
import org.opensearch.core.ParseField;
import org.opensearch.core.common.bytes.BytesArray;
import org.opensearch.core.xcontent.DeprecationHandler;
import org.opensearch.core.xcontent.NamedXContentRegistry;
import org.opensearch.search.SearchExtBuilder;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;
import org.opensearch.search.builder.SearchSourceBuilder;
import org.opensearch.search.internal.InternalSearchResponse;

/** Builds search requests, hits and responses for tests. */
final class Searches {
    private static final NamedXContentRegistry REGISTRY =
            new NamedXContentRegistry(List.of(new NamedXContentRegistry.Entry(
                    SearchExtBuilder.class,
                    new ParseField(RelevalExtension.NAME),
                    (parser, context) -> RelevalExtension.parse(parser))));

    /** Parses a search body the way OpenSearch does, with the plugin's extension registered. */
    static SearchSourceBuilder source(String json) throws IOException {
        try (var parser = JsonXContent.jsonXContent.createParser(
                REGISTRY, DeprecationHandler.THROW_UNSUPPORTED_OPERATION, json)) {
            return SearchSourceBuilder.fromXContent(parser);
        }
    }

    /** Parses the contents of {@code ext.releval}. */
    static RelevalExtension.Parameters releval(String json) throws IOException {
        var source = source("{\"ext\":{\"releval\":" + json + "}}");
        return ((RelevalExtension) source.ext().getFirst()).parameters();
    }

    static SearchHit hit(String id) {
        return new SearchHit(0, id, Map.of(), Map.of());
    }

    static SearchHit hit(String id, String sourceJson) {
        var hit = hit(id);
        hit.sourceRef(new BytesArray(sourceJson));
        return hit;
    }

    static SearchHit hitWithField(String id, String field, Object... values) {
        return new SearchHit(0, id, Map.of(field, new DocumentField(field, List.of(values))), Map.of());
    }

    static SearchResponse response(SearchHit... hits) {
        var searchHits = new SearchHits(hits, new TotalHits(hits.length, TotalHits.Relation.EQUAL_TO), 1f);
        var internal = new InternalSearchResponse(searchHits, null, null, null, false, null, 1, List.of(), List.of());
        return new SearchResponse(
                internal, null, 1, 1, 0, 3, ShardSearchFailure.EMPTY_ARRAY, SearchResponse.Clusters.EMPTY);
    }

    private Searches() {}
}
