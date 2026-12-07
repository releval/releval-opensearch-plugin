/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.grpc;

import com.google.protobuf.ListValue;
import com.google.protobuf.NullValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Timestamp;
import com.google.protobuf.Value;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import user_behavior_insights.v1.UserBehaviorInsights.TrackQueryRequest;

/**
 * Releval's {@code TrackQueryRequest}, built from JDK types.
 *
 * <p>Protobuf's classes are shaded into private packages that the plugin can't refer to, so the plugin builds
 * requests with {@link #builder(String)}, which writes straight into the protobuf request.
 */
public final class TrackQuery {
    private final TrackQueryRequest request;

    private TrackQuery(TrackQueryRequest request) {
        this.request = request;
    }

    /** Starts a request for the query as the user entered it. */
    public static Builder builder(String userQuery) {
        return new Builder(userQuery);
    }

    /** The request's encoded size. Protobuf computes it once, and reuses it when the request is sent. */
    public int serializedSize() {
        return request.getSerializedSize();
    }

    TrackQueryRequest request() {
        return request;
    }

    /**
     * Builds a {@link TrackQuery}. Optional fields that are never set, or are set to {@code null}, are absent from
     * the request.
     */
    public static final class Builder {
        private final TrackQueryRequest.Builder request = TrackQueryRequest.newBuilder();

        private Builder(String userQuery) {
            request.setUserQuery(Objects.requireNonNull(userQuery, "userQuery"));
        }

        public Builder queryId(@Nullable String queryId) {
            return optional(queryId, request::setQueryId);
        }

        public Builder queryResponseId(@Nullable String queryResponseId) {
            return optional(queryResponseId, request::setQueryResponseId);
        }

        public Builder application(@Nullable String application) {
            return optional(application, request::setApplication);
        }

        public Builder clientId(@Nullable String clientId) {
            return optional(clientId, request::setClientId);
        }

        public Builder objectIdField(@Nullable String objectIdField) {
            return optional(objectIdField, request::setObjectIdField);
        }

        public Builder timestamp(@Nullable Instant timestamp) {
            return optional(
                    timestamp,
                    value -> request.setTimestamp(Timestamp.newBuilder()
                            .setSeconds(value.getEpochSecond())
                            .setNanos(value.getNano())));
        }

        /**
         * Adds attributes as parsed from JSON: strings, numbers, booleans, {@code null}, lists and maps. Numbers
         * become doubles, because protobuf's {@code Struct} has no integer type.
         *
         * @throws IllegalArgumentException if an attribute holds a value that JSON can't represent
         */
        public Builder queryAttributes(Map<String, ?> attributes) {
            attributes.forEach((name, value) -> request.putQueryAttributes(name, value(value)));
            return this;
        }

        /** Adds the IDs of the query's results, in order. */
        public Builder hitIds(List<String> hitIds) {
            request.addAllQueryResponseHitIds(hitIds);
            return this;
        }

        public TrackQuery build() {
            return new TrackQuery(request.build());
        }

        private <T> Builder optional(@Nullable T value, Consumer<T> setter) {
            if (value != null) {
                setter.accept(value);
            }
            return this;
        }
    }

    private static Value value(@Nullable Object value) {
        var builder = Value.newBuilder();
        return switch (value) {
            case null -> builder.setNullValue(NullValue.NULL_VALUE).build();
            case String text -> builder.setStringValue(text).build();
            case Boolean flag -> builder.setBoolValue(flag).build();
            case Number number -> builder.setNumberValue(number.doubleValue()).build();
            case Map<?, ?> map -> builder.setStructValue(struct(map)).build();
            case List<?> list -> builder.setListValue(list(list)).build();
            default ->
                throw new IllegalArgumentException(
                        "A query attribute can't hold a " + value.getClass().getName());
        };
    }

    private static Struct struct(Map<?, ?> map) {
        var struct = Struct.newBuilder();
        map.forEach((name, value) -> struct.putFields(String.valueOf(name), value(value)));
        return struct.build();
    }

    private static ListValue list(List<?> list) {
        var values = ListValue.newBuilder();
        list.forEach(value -> values.addValues(value(value)));
        return values.build();
    }
}
