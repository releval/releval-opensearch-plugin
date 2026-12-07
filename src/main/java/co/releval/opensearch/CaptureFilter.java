/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.opensearch.action.ActionRequest;
import org.opensearch.action.search.SearchAction;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.support.ActionFilterChain;
import org.opensearch.common.settings.ClusterSettings;
import org.opensearch.common.settings.Settings;
import org.opensearch.core.action.ActionListener;
import org.opensearch.core.action.ActionResponse;
import org.opensearch.search.SearchExtBuilder;
import org.opensearch.search.aggregations.InternalAggregations;
import org.opensearch.search.internal.InternalSearchResponse;
import org.opensearch.search.profile.SearchProfileShardResults;
import org.opensearch.tasks.Task;

/**
 * Captures searches that carry {@code ext.releval} and adds their correlation IDs to the response, while
 * {@code releval.enabled} is true. Otherwise, searches pass through untouched.
 *
 * <p>The {@code ActionFilter} signature differs between OpenSearch 2 and 3, so each build has a small
 * {@code RelevalActionFilter} that delegates here. {@code _msearch} reaches this filter once per search.
 */
final class CaptureFilter {
    /** Runs after other filters, such as the Security plugin's, so only authorized searches are captured. */
    static final int ORDER = Integer.MAX_VALUE;

    /** Builds the transport's request for a capture and its ordered hit IDs; see {@link RelevalClient}. */
    @FunctionalInterface
    interface RequestFactory {
        RelevalClient.Request newRequest(QueryCapture capture, List<String> hitIds) throws IOException;
    }

    private final CaptureSender sender;
    private final RequestFactory requests;
    private final Clock clock;
    private volatile boolean enabled;
    private volatile boolean captureQueryBody;

    CaptureFilter(Settings settings, CaptureSender sender, RequestFactory requests) {
        this(settings, sender, requests, Clock.systemUTC());
    }

    CaptureFilter(Settings settings, CaptureSender sender, RequestFactory requests, Clock clock) {
        this.sender = sender;
        this.requests = requests;
        this.clock = clock;
        this.enabled = RelevalSettings.ENABLED.get(settings);
        this.captureQueryBody = RelevalSettings.CAPTURE_QUERY_BODY.get(settings);
    }

    /** Follows changes to the dynamic settings, such as persistent cluster settings. */
    void listenTo(ClusterSettings clusterSettings) {
        clusterSettings.addSettingsUpdateConsumer(RelevalSettings.ENABLED, value -> enabled = value);
        clusterSettings.addSettingsUpdateConsumer(
                RelevalSettings.CAPTURE_QUERY_BODY, value -> captureQueryBody = value);
    }

    <Request extends ActionRequest, Response extends ActionResponse> void apply(
            Task task,
            String action,
            Request request,
            ActionListener<Response> listener,
            ActionFilterChain<Request, Response> chain) {
        if (!(enabled && SearchAction.NAME.equals(action) && request instanceof SearchRequest search)) {
            chain.proceed(task, action, request, listener);
            return;
        }
        var extension = extensionOf(search);
        if (extension.isEmpty()) {
            chain.proceed(task, action, request, listener);
            return;
        }
        QueryCapture capture;
        try {
            capture = QueryCapture.from(extension.get().parameters(), clock.instant());
        } catch (IllegalArgumentException e) {
            listener.onFailure(e);
            return;
        }
        var deliverable = withQueryBody(capture, search);
        chain.proceed(
                task,
                action,
                request,
                ActionListener.delegateFailure(
                        listener,
                        (delegate, response) -> delegate.onResponse(complete(response, capture, deliverable))));
    }

    private static Optional<RelevalExtension> extensionOf(SearchRequest search) {
        var source = search.source();
        if (source == null) {
            return Optional.empty();
        }
        return source.ext().stream()
                .filter(RelevalExtension.class::isInstance)
                .map(RelevalExtension.class::cast)
                .findFirst();
    }

    /** The capture to deliver once results arrive, or empty if its query body could not be recorded. */
    private Optional<QueryCapture> withQueryBody(QueryCapture capture, SearchRequest search) {
        if (!captureQueryBody) {
            return Optional.of(capture);
        }
        try {
            return Optional.of(capture.withQueryBody(search.source()));
        } catch (IOException | RuntimeException e) {
            sender.recordFailure(e);
            return Optional.empty();
        }
    }

    /** Queues the capture and adds its correlation IDs. Capture problems never fail the search. */
    @SuppressWarnings("unchecked")
    private <Response> Response complete(Response response, QueryCapture capture, Optional<QueryCapture> deliverable) {
        if (!(response instanceof SearchResponse search)) {
            return response;
        }
        deliverable.ifPresent(completed -> enqueue(completed, search));
        try {
            return (Response) withCorrelation(search, capture.correlation());
        } catch (RuntimeException e) {
            sender.recordFailure(e);
            return response;
        }
    }

    private void enqueue(QueryCapture capture, SearchResponse search) {
        try {
            sender.offer(requests.newRequest(capture, capture.hitIds(search.getHits())));
        } catch (IOException | RuntimeException e) {
            sender.recordFailure(e);
        }
    }

    /** Copies the response with {@code extension} replacing any existing {@code ext.releval}. */
    static SearchResponse withCorrelation(SearchResponse response, RelevalExtension extension) {
        var sections = response.getInternalResponse();
        var extensions = new ArrayList<SearchExtBuilder>(sections.getSearchExtBuilders());
        extensions.removeIf(existing -> existing.getWriteableName().equals(RelevalExtension.NAME));
        extensions.add(extension);
        var profile = response.getProfileResults();
        var internal = new InternalSearchResponse(
                response.getHits(),
                (InternalAggregations) response.getAggregations(),
                response.getSuggest(),
                profile == null || profile.isEmpty() ? null : new SearchProfileShardResults(profile),
                response.isTimedOut(),
                response.isTerminatedEarly(),
                response.getNumReducePhases(),
                extensions,
                sections.getProcessorResult());
        return new SearchResponse(
                internal,
                response.getScrollId(),
                response.getTotalShards(),
                response.getSuccessfulShards(),
                response.getSkippedShards(),
                response.getTook().millis(),
                response.getPhaseTook(),
                response.getShardFailures(),
                response.getClusters(),
                response.pointInTimeId());
    }
}
