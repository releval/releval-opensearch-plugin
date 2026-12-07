/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static org.opensearch.core.xcontent.ConstructingObjectParser.optionalConstructorArg;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.opensearch.core.ParseField;
import org.opensearch.core.common.io.stream.StreamInput;
import org.opensearch.core.common.io.stream.StreamOutput;
import org.opensearch.core.xcontent.ConstructingObjectParser;
import org.opensearch.core.xcontent.XContentBuilder;
import org.opensearch.core.xcontent.XContentParser;
import org.opensearch.search.SearchExtBuilder;

/**
 * The {@code ext.releval} search extension.
 *
 * <p>In a search request it marks the search for capture and carries the caller's metadata. In the response it
 * returns the IDs that correlate later user behavior events with the captured query.
 */
public final class RelevalExtension extends SearchExtBuilder {
    /** The extension's name, {@code releval}, under {@code ext} in search requests and responses. */
    public static final String NAME = "releval";

    /** The extension's fields as supplied. Each may be {@code null}; {@link QueryCapture} validates them. */
    record Parameters(
            @Nullable String userQuery,
            @Nullable String queryId,
            @Nullable String queryResponseId,
            @Nullable String application,
            @Nullable String clientId,
            @Nullable String objectIdField,
            @Nullable String timestamp,
            @Nullable Map<String, Object> queryAttributes) {}

    @SuppressWarnings("unchecked")
    private static final ConstructingObjectParser<RelevalExtension, Void> PARSER = new ConstructingObjectParser<>(
            NAME,
            false,
            args -> new RelevalExtension(new Parameters(
                    (String) args[0],
                    (String) args[1],
                    (String) args[2],
                    (String) args[3],
                    (String) args[4],
                    (String) args[5],
                    (String) args[6],
                    (Map<String, Object>) args[7])));

    static {
        // Declaration order is the order of the constructor arguments above.
        for (String field : List.of(
                "user_query",
                "query_id",
                "query_response_id",
                "application",
                "client_id",
                "object_id_field",
                "timestamp")) {
            PARSER.declareStringOrNull(optionalConstructorArg(), new ParseField(field));
        }
        PARSER.declareObjectOrNull(
                optionalConstructorArg(),
                (parser, context) -> parser.mapOrdered(),
                null,
                new ParseField("query_attributes"));
    }

    private final Parameters parameters;

    RelevalExtension(Parameters parameters) {
        this.parameters = Objects.requireNonNull(parameters);
    }

    /**
     * Reads an extension sent between nodes.
     *
     * @param in the stream written by {@link #writeTo(StreamOutput)}
     * @throws IOException if the stream cannot be read
     */
    public RelevalExtension(StreamInput in) throws IOException {
        this(new Parameters(
                in.readOptionalString(),
                in.readOptionalString(),
                in.readOptionalString(),
                in.readOptionalString(),
                in.readOptionalString(),
                in.readOptionalString(),
                in.readOptionalString(),
                in.readBoolean() ? in.readMap() : null));
    }

    /**
     * Parses {@code ext.releval} from a search request, rejecting unknown fields and values of the wrong type.
     *
     * @param parser a parser positioned at the extension's object
     * @return the extension
     * @throws IOException if the request cannot be read
     */
    public static RelevalExtension parse(XContentParser parser) throws IOException {
        return PARSER.parse(parser, null);
    }

    /** The response extension, which returns the captured query's correlation IDs. */
    static RelevalExtension correlation(String queryId, String queryResponseId) {
        return new RelevalExtension(new Parameters(null, queryId, queryResponseId, null, null, null, null, null));
    }

    Parameters parameters() {
        return parameters;
    }

    @Override
    public String getWriteableName() {
        return NAME;
    }

    @Override
    public void writeTo(StreamOutput out) throws IOException {
        out.writeOptionalString(parameters.userQuery());
        out.writeOptionalString(parameters.queryId());
        out.writeOptionalString(parameters.queryResponseId());
        out.writeOptionalString(parameters.application());
        out.writeOptionalString(parameters.clientId());
        out.writeOptionalString(parameters.objectIdField());
        out.writeOptionalString(parameters.timestamp());
        out.writeBoolean(parameters.queryAttributes() != null);
        if (parameters.queryAttributes() != null) {
            out.writeMap(parameters.queryAttributes());
        }
    }

    @Override
    public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
        builder.startObject(NAME);
        field(builder, "user_query", parameters.userQuery());
        field(builder, "query_id", parameters.queryId());
        field(builder, "query_response_id", parameters.queryResponseId());
        field(builder, "application", parameters.application());
        field(builder, "client_id", parameters.clientId());
        field(builder, "object_id_field", parameters.objectIdField());
        field(builder, "timestamp", parameters.timestamp());
        if (parameters.queryAttributes() != null) {
            builder.field("query_attributes", parameters.queryAttributes());
        }
        return builder.endObject();
    }

    private static void field(XContentBuilder builder, String name, @Nullable String value) throws IOException {
        if (value != null) {
            builder.field(name, value);
        }
    }

    @Override
    public boolean equals(@Nullable Object other) {
        return other instanceof RelevalExtension extension && parameters.equals(extension.parameters);
    }

    @Override
    public int hashCode() {
        return parameters.hashCode();
    }
}
