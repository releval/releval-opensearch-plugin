/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.opensearch.common.SuppressForbidden;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.util.concurrent.OpenSearchExecutors;
import org.opensearch.common.util.concurrent.ThreadContext;

/**
 * HTTP requests to Releval, shared by OAuth and the JSON query API.
 *
 * <p>Each request has an overall deadline, including connection setup and reading the body. Redirects are not
 * followed and requests are never retried.
 */
final class RelevalHttp implements Closeable {
    /** Releval's responses are small. A larger body means the URL points somewhere else. */
    static final int MAX_BODY_BYTES = 16 * 1024;

    record Response(int status, String body) {
        boolean successful() {
            return status >= 200 && status < 300;
        }
    }

    /** The client's own tasks never block, so a few threads serve any number of requests. */
    private static final int CLIENT_THREADS = 4;

    private final ExecutorService executor;
    private final HttpClient client;
    private final Duration requestTimeout;

    RelevalHttp(Settings settings) {
        this.requestTimeout = RelevalSettings.requestTimeout(settings);
        // The JDK's default executor creates threads that OpenSearch 2's security manager doesn't let plugins
        // manage, so the client runs on OpenSearch-style threads of its own.
        executor = OpenSearchExecutors.newScaling(
                "releval-http",
                0,
                CLIENT_THREADS,
                30,
                TimeUnit.SECONDS,
                OpenSearchExecutors.daemonThreadFactory(settings, "releval-http"),
                new ThreadContext(settings));
        client = Privileged.call(() -> HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(RelevalSettings.connectTimeout(settings))
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(executor)
                .build());
    }

    /** Starts a POST request to {@code uri} with this client's request timeout. */
    HttpRequest.Builder post(URI uri, String contentType, HttpRequest.BodyPublisher body) {
        return HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .header("Content-Type", contentType)
                .POST(body);
    }

    Response send(HttpRequest request) throws IOException {
        var exchange = Privileged.call(() -> client.sendAsync(request, info -> new BoundedBody()));
        try {
            var response = exchange.get(requestTimeout.toNanos(), TimeUnit.NANOSECONDS);
            return new Response(response.statusCode(), response.body());
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("Releval did not respond within " + requestTimeout.toMillis() + "ms");
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException cause
                    ? cause
                    : new IOException("Releval request failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for Releval");
        } finally {
            abandon(exchange);
        }
    }

    /** Releases the exchange's connection if it is still running. No-op once it has completed. */
    @SuppressForbidden(reason = "The JDK HTTP client only abandons an exchange when cancelled with interruption")
    private static void abandon(CompletableFuture<?> exchange) {
        exchange.cancel(true);
    }

    @Override
    public void close() {
        Privileged.run(client::shutdownNow);
        executor.shutdownNow();
    }

    /** Collects a UTF-8 body, failing once it exceeds {@link #MAX_BODY_BYTES}. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<String> {
        private final CompletableFuture<String> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.@Nullable Subscription subscription;

        @Override
        public CompletionStage<String> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (body.isDone()) {
                    return;
                }
                if (bytes.size() + buffer.remaining() > MAX_BODY_BYTES) {
                    Objects.requireNonNull(subscription, "onSubscribe precedes onNext")
                            .cancel();
                    body.completeExceptionally(
                            new IOException("Releval's response was larger than " + MAX_BODY_BYTES + " bytes"));
                    return;
                }
                var chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable error) {
            body.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            body.complete(bytes.toString(StandardCharsets.UTF_8));
        }
    }
}
