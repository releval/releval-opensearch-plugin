/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import org.opensearch.action.ActionRequest;
import org.opensearch.action.support.ActionFilter;
import org.opensearch.action.support.ActionFilterChain;
import org.opensearch.action.support.ActionRequestMetadata;
import org.opensearch.core.action.ActionListener;
import org.opensearch.core.action.ActionResponse;
import org.opensearch.tasks.Task;

/** Adapts {@link CaptureFilter} to OpenSearch 3's {@code ActionFilter}. */
final class RelevalActionFilter implements ActionFilter {
    private final CaptureFilter filter;

    RelevalActionFilter(CaptureFilter filter) {
        this.filter = filter;
    }

    @Override
    public int order() {
        return CaptureFilter.ORDER;
    }

    @Override
    public <Request extends ActionRequest, Response extends ActionResponse> void apply(
            Task task,
            String action,
            Request request,
            ActionRequestMetadata<Request, Response> metadata,
            ActionListener<Response> listener,
            ActionFilterChain<Request, Response> chain) {
        filter.apply(task, action, request, listener, chain);
    }
}
