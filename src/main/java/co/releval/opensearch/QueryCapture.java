/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.opensearch.search.SearchHit;
import org.opensearch.search.SearchHits;
import org.opensearch.search.builder.SearchSourceBuilder;

/**
 * A validated {@code ext.releval} request, completed with defaults, ready to be recorded with the search's results.
 * Each {@link RelevalClient} builds its own request from it and the hit IDs.
 *
 * <p>{@code application}, {@code clientId} and {@code objectIdField} are {@code null} when absent.
 */
record QueryCapture(
        String userQuery,
        String queryId,
        String queryResponseId,
        @Nullable String application,
        @Nullable String clientId,
        @Nullable String objectIdField,
        Instant timestamp,
        Map<String, Object> queryAttributes) {

    /** Releval's limit for identifiers. */
    static final int MAX_IDENTIFIER_LENGTH = 100;

    /** The attribute that holds the search body. The plugin owns it and overwrites any supplied value. */
    static final String QUERY_BODY_ATTRIBUTE = "query";

    /**
     * Validates the request's extension and fills in defaults: random correlation IDs and the request time.
     *
     * @throws IllegalArgumentException if the extension is invalid, which fails the search with a 400 response
     */
    static QueryCapture from(RelevalExtension.Parameters request, Instant now) {
        var userQuery = request.userQuery();
        if (userQuery == null || userQuery.isBlank()) {
            throw new IllegalArgumentException("[ext.releval.user_query] must not be empty");
        }
        requireIdentifier("query_id", request.queryId());
        requireIdentifier("application", request.application());
        requireIdentifier("client_id", request.clientId());
        requireIdentifier("object_id_field", request.objectIdField());
        var timestamp = request.timestamp();
        var queryAttributes = request.queryAttributes();
        return new QueryCapture(
                userQuery,
                idOrRandom(request.queryId()),
                idOrRandom(request.queryResponseId()),
                request.application(),
                request.clientId(),
                request.objectIdField(),
                timestamp == null ? now : parseTimestamp(timestamp),
                queryAttributes == null ? Map.of() : Collections.unmodifiableMap(queryAttributes));
    }

    /** Returns a copy that records the search body, without {@code ext.releval}, as a query attribute. */
    QueryCapture withQueryBody(SearchSourceBuilder source) throws IOException {
        var body = source.shallowCopy()
                .ext(source.ext().stream()
                        .filter(extension -> !(extension instanceof RelevalExtension))
                        .toList());
        var attributes = new LinkedHashMap<>(queryAttributes);
        attributes.put(QUERY_BODY_ATTRIBUTE, Json.toString(body));
        return new QueryCapture(
                userQuery,
                queryId,
                queryResponseId,
                application,
                clientId,
                objectIdField,
                timestamp,
                Collections.unmodifiableMap(attributes));
    }

    /** The response extension that returns this capture's correlation IDs. */
    RelevalExtension correlation() {
        return RelevalExtension.correlation(queryId, queryResponseId);
    }

    /**
     * The IDs of the hits, in returned order.
     *
     * @throws IllegalArgumentException if a hit lacks a usable {@link #objectIdField()} value
     */
    List<String> hitIds(SearchHits hits) {
        return Arrays.stream(hits.getHits())
                .map(hit -> objectId(hit, objectIdField))
                .toList();
    }

    /**
     * The hit's {@code _id}, or the value of {@code field}. A custom field is read from the hit's returned fields
     * first, then from its {@code _source}, where it may be a dotted path.
     */
    static String objectId(SearchHit hit, @Nullable String field) {
        if (field == null || field.isEmpty() || field.equals("_id")) {
            return hit.getId();
        }
        var returned = hit.field(field);
        Object value = returned != null
                ? (returned.getValues().size() == 1 ? returned.getValue() : null)
                : sourceValue(hit.getSourceAsMap(), field);
        return switch (value) {
            case String id when !id.isEmpty() -> id;
            case Number id -> id.toString();
            case null, default ->
                throw new IllegalArgumentException(
                        "[" + field + "] is missing from a hit, or is not a single string or number");
        };
    }

    private static @Nullable Object sourceValue(@Nullable Map<String, Object> source, String path) {
        Object value = source;
        for (String key : path.split("\\.", -1)) {
            value = value instanceof Map<?, ?> map ? map.get(key) : null;
        }
        return value;
    }

    private static void requireIdentifier(String field, @Nullable String value) {
        if (value != null && value.length() > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException(
                    "[ext.releval." + field + "] must be at most " + MAX_IDENTIFIER_LENGTH + " characters");
        }
    }

    private static String idOrRandom(@Nullable String id) {
        return id == null || id.isEmpty() ? UUID.randomUUID().toString() : id;
    }

    private static Instant parseTimestamp(String value) {
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeException e) {
            throw new IllegalArgumentException(
                    "[ext.releval.timestamp] must be an ISO-8601 timestamp with an offset, such as 2026-01-02T03:04:05Z",
                    e);
        }
    }
}
