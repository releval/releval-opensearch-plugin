/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static co.releval.opensearch.Searches.hit;
import static co.releval.opensearch.Searches.response;
import static org.assertj.core.api.Assertions.assertThat;

import co.releval.opensearch.CaptureSender.Limits;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.opensearch.action.search.SearchAction;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.search.ShardSearchFailure;
import org.opensearch.common.io.stream.BytesStreamOutput;
import org.opensearch.common.settings.ClusterSettings;
import org.opensearch.common.settings.Settings;
import org.opensearch.core.action.ActionListener;
import org.opensearch.core.common.io.stream.NamedWriteableAwareStreamInput;
import org.opensearch.core.common.io.stream.NamedWriteableRegistry;
import org.opensearch.core.tasks.TaskId;
import org.opensearch.search.SearchExtBuilder;
import org.opensearch.search.internal.InternalSearchResponse;
import org.opensearch.tasks.Task;

class CaptureFilterTests {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC);
    private static final Settings ENABLED =
            Settings.builder().put("releval.enabled", true).build();
    private static final Task TASK = new Task(1, "transport", SearchAction.NAME, "", TaskId.EMPTY_TASK_ID, Map.of());

    /** What the filter asked the transport to build a request for. */
    private record Requested(QueryCapture capture, List<String> hitIds) {}

    private final List<Requested> requested = new CopyOnWriteArrayList<>();
    private final CaptureSender sender =
            new CaptureSender(Settings.EMPTY, new Limits(1, 10, 1 << 20, 1 << 20), () -> {});

    @AfterEach
    void stopSender() throws IOException {
        sender.close();
    }

    @Test
    void passesUnmarkedSearchesThroughUntouched() throws IOException {
        var original = response(hit("doc-1"));

        var result = search(ENABLED, "{\"size\":1}", original);

        assertThat(result).isSameAs(original);
        assertThat(requested).isEmpty();
        assertThat(sender.stats().queued()).isZero();
    }

    @Test
    void capturesMarkedSearchesAndReturnsTheirCorrelationIds() throws IOException {
        var result = search(
                ENABLED,
                "{\"size\":2,\"ext\":{\"releval\":{\"user_query\":\"coats\",\"query_id\":\"q1\",\"application\":\"catalog\"}}}",
                response(hit("doc-2"), hit("doc-1")));

        assertThat(requested).singleElement().satisfies(capture -> {
            assertThat(capture.capture().userQuery()).isEqualTo("coats");
            assertThat(capture.capture().queryId()).isEqualTo("q1");
            assertThat(capture.capture().application()).isEqualTo("catalog");
            assertThat(capture.capture().timestamp()).isEqualTo(CLOCK.instant());
            assertThat(capture.capture().queryAttributes()).isEqualTo(Map.of("query", "{\"size\":2}"));
            assertThat(capture.hitIds()).containsExactly("doc-2", "doc-1");
            assertThat(correlation(result)).isEqualTo(capture.capture().correlation());
        });
        assertThat(sender.stats().queued()).isOne();
    }

    @Test
    void leavesTheQueryBodyOutWhenDisabled() throws IOException {
        var settings = Settings.builder()
                .put(ENABLED)
                .put("releval.capture_query_body", false)
                .build();

        search(settings, "{\"size\":0,\"ext\":{\"releval\":{\"user_query\":\"q\"}}}", response());

        assertThat(requested).singleElement().satisfies(capture -> {
            assertThat(capture.capture().queryAttributes()).isEmpty();
            assertThat(capture.hitIds()).isEmpty();
        });
    }

    @Test
    void passesMarkedSearchesThroughWhileCaptureIsDisabled() throws IOException {
        var original = response(hit("doc-1"));

        var result = search(Settings.EMPTY, "{\"ext\":{\"releval\":{\"user_query\":\"q\"}}}", original);

        assertThat(result).isSameAs(original);
        assertThat(requested).isEmpty();
    }

    @Test
    void followsUpdatesToTheDynamicSettings() throws IOException {
        var filter = filter(Settings.EMPTY);
        var clusterSettings = new ClusterSettings(
                Settings.EMPTY, Set.of(RelevalSettings.ENABLED, RelevalSettings.CAPTURE_QUERY_BODY));
        filter.listenTo(clusterSettings);
        var body = "{\"size\":0,\"ext\":{\"releval\":{\"user_query\":\"q\"}}}";

        search(filter, body, response());
        assertThat(requested).as("captured before capture was enabled").isEmpty();

        clusterSettings.applySettings(Settings.builder()
                .put("releval.enabled", true)
                .put("releval.capture_query_body", false)
                .build());
        search(filter, body, response());
        assertThat(requested)
                .singleElement()
                .satisfies(capture -> assertThat(capture.capture().queryAttributes())
                        .as("query attributes without the query body")
                        .isEmpty());

        clusterSettings.applySettings(
                Settings.builder().put("releval.enabled", false).build());
        search(filter, body, response());
        assertThat(requested).as("captured after capture was disabled").hasSize(1);
    }

    @Test
    void rejectsInvalidCapturesWithoutSearching() throws IOException {
        var request =
                new SearchRequest("products").source(Searches.source("{\"ext\":{\"releval\":{\"user_query\":\" \"}}}"));
        var failure = new AtomicReference<Exception>();

        filter(ENABLED)
                .apply(
                        TASK,
                        SearchAction.NAME,
                        request,
                        ActionListener.<SearchResponse>wrap(
                                response -> {
                                    throw new AssertionError("Search should fail");
                                },
                                failure::set),
                        (task, action, searchRequest, listener) -> {
                            throw new AssertionError("Search should not run");
                        });

        assertThat(failure.get()).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("user_query");
    }

    @Test
    void returnsResultsWhenACaptureCannotBeCompleted() throws IOException {
        var result = search(
                ENABLED,
                "{\"ext\":{\"releval\":{\"user_query\":\"q\",\"query_id\":\"q1\",\"object_id_field\":\"sku\"}}}",
                response(hit("doc-1")));

        assertThat(correlation(result).parameters().queryId()).isEqualTo("q1");
        assertThat(requested).isEmpty();
        assertThat(sender.stats().failed()).isOne();
        assertThat(sender.stats().queued()).isZero();
    }

    @Test
    void returnsResultsWhenARequestCannotBeBuilt() throws IOException {
        var request =
                new SearchRequest("products").source(Searches.source("{\"ext\":{\"releval\":{\"user_query\":\"q\"}}}"));
        var result = new AtomicReference<SearchResponse>();
        CaptureFilter.RequestFactory failing = (capture, hitIds) -> {
            throw new IOException("cannot build the request");
        };

        new CaptureFilter(ENABLED, sender, failing, CLOCK)
                .apply(
                        TASK,
                        SearchAction.NAME,
                        request,
                        ActionListener.<SearchResponse>wrap(result::set, e -> {
                            throw new AssertionError(e);
                        }),
                        (task, action, searchRequest, listener) -> listener.onResponse(response()));

        assertThat(correlation(responded(result)).parameters().queryResponseId())
                .isNotBlank();
        assertThat(sender.stats().failed()).isOne();
        assertThat(sender.stats().queued()).isZero();
    }

    @Test
    void passesSearchFailuresOnWithoutCapturing() throws IOException {
        var request =
                new SearchRequest("products").source(Searches.source("{\"ext\":{\"releval\":{\"user_query\":\"q\"}}}"));
        var failure = new AtomicReference<Exception>();
        var cause = new IllegalStateException("search failed");

        filter(ENABLED)
                .apply(
                        TASK,
                        SearchAction.NAME,
                        request,
                        ActionListener.<SearchResponse>wrap(
                                response -> {
                                    throw new AssertionError("Search should fail");
                                },
                                failure::set),
                        (task, action, searchRequest, listener) -> listener.onFailure(cause));

        assertThat(failure.get()).isSameAs(cause);
        assertThat(requested).isEmpty();
    }

    @Test
    void correlationSurvivesTheTransportLayerAndKeepsResponseMetadata() throws IOException {
        var original = new SearchResponse(
                InternalSearchResponse.empty(),
                null,
                2,
                2,
                1,
                7,
                ShardSearchFailure.EMPTY_ARRAY,
                SearchResponse.Clusters.EMPTY,
                "pit-id");
        var registry = new NamedWriteableRegistry(List.of(new NamedWriteableRegistry.Entry(
                SearchExtBuilder.class, RelevalExtension.NAME, RelevalExtension::new)));

        var response = CaptureFilter.withCorrelation(original, RelevalExtension.correlation("q1", "r1"));

        try (var out = new BytesStreamOutput()) {
            response.writeTo(out);
            var restored = new SearchResponse(
                    new NamedWriteableAwareStreamInput(out.bytes().streamInput(), registry));
            assertThat(restored.pointInTimeId()).isEqualTo("pit-id");
            assertThat(restored.getTook().millis()).isEqualTo(7);
            assertThat(restored.getTotalShards()).isEqualTo(2);
            assertThat(restored.getSkippedShards()).isEqualTo(1);
            var json = Json.parse(restored.toString());
            assertThat(json)
                    .containsEntry("ext", Map.of("releval", Map.of("query_id", "q1", "query_response_id", "r1")))
                    .doesNotContainKey("profile");
        }
    }

    private CaptureFilter filter(Settings settings) {
        return new CaptureFilter(
                settings,
                sender,
                (capture, hitIds) -> {
                    requested.add(new Requested(capture, hitIds));
                    return new RelevalClient.Request() {
                        @Override
                        public int size() {
                            return 1;
                        }

                        @Override
                        public void send() {}
                    };
                },
                CLOCK);
    }

    private SearchResponse search(Settings settings, String body, SearchResponse response) throws IOException {
        return search(filter(settings), body, response);
    }

    private static SearchResponse search(CaptureFilter filter, String body, SearchResponse response)
            throws IOException {
        var request = new SearchRequest("products").source(Searches.source(body));
        var result = new AtomicReference<SearchResponse>();
        filter.apply(
                TASK,
                SearchAction.NAME,
                request,
                ActionListener.<SearchResponse>wrap(result::set, e -> {
                    throw new AssertionError(e);
                }),
                (task, action, searchRequest, listener) -> listener.onResponse(response));
        return responded(result);
    }

    /** The filter responds before {@code apply} returns, because the tests' searches complete immediately. */
    private static SearchResponse responded(AtomicReference<SearchResponse> result) {
        return Objects.requireNonNull(result.get(), "The filter did not respond");
    }

    private static RelevalExtension correlation(SearchResponse response) {
        return response.getInternalResponse().getSearchExtBuilders().stream()
                .filter(RelevalExtension.class::isInstance)
                .map(RelevalExtension.class::cast)
                .findFirst()
                .orElseThrow();
    }
}
