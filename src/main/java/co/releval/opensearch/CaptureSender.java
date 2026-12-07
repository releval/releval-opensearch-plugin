/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.util.concurrent.OpenSearchExecutors;
import org.opensearch.common.util.concurrent.ThreadContext;

/**
 * Sends captured queries' requests on a few daemon threads, so Releval's latency and availability never hold up
 * searches.
 *
 * <p>A request is dropped, rather than queued, when its encoded size is too large or when the queue's record count
 * or byte budget is full. Failed requests are counted and not retried. Totals are logged every minute.
 */
final class CaptureSender implements Closeable {
    record Limits(int workers, int queueSize, long maxQueueBytes, long maxRecordBytes) {
        static Limits from(Settings settings) {
            return new Limits(
                    RelevalSettings.WORKERS.get(settings),
                    RelevalSettings.QUEUE_SIZE.get(settings),
                    RelevalSettings.QUEUE_BYTES.get(settings).getBytes(),
                    RelevalSettings.MAX_RECORD_BYTES.get(settings).getBytes());
        }
    }

    /** Totals since the node started. {@code retainedBytes} is the encoded size of queued and in-flight requests. */
    record Stats(long queued, long sent, long failed, long dropped, long retainedBytes) {}

    private static final Logger LOG = LogManager.getLogger(CaptureSender.class);
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(5);
    private static final Duration REPORT_INTERVAL = Duration.ofMinutes(1);
    private static final Duration WARNING_INTERVAL = Duration.ofMinutes(1);

    private final Limits limits;
    private final Closeable client;
    private final ThreadContext threadContext;
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService reporter;
    private final AtomicLong retainedBytes = new AtomicLong();
    private final LongAdder queued = new LongAdder();
    private final LongAdder sent = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private final AtomicLong lastWarningNanos = new AtomicLong();

    /** Starts sending with the limits in {@code settings}, and closes {@code client} when it closes. */
    static CaptureSender start(Settings settings, RelevalClient client) {
        try {
            return new CaptureSender(settings, Limits.from(settings), client);
        } catch (RuntimeException e) {
            try {
                client.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    CaptureSender(Settings settings, Limits limits, Closeable client) {
        this.limits = limits;
        this.client = client;
        threadContext = new ThreadContext(settings);
        workers = OpenSearchExecutors.newFixed(
                "releval-sender",
                limits.workers(),
                limits.queueSize(),
                OpenSearchExecutors.daemonThreadFactory(settings, "releval-sender"),
                threadContext);
        // Start the threads now, at node startup, rather than lazily on a search thread.
        workers.prestartAllCoreThreads();
        reporter = Executors.newSingleThreadScheduledExecutor(
                OpenSearchExecutors.daemonThreadFactory(settings, "releval-reporter"));
        // Reporting only logs, and stops when close() shuts the reporter down.
        var unused = reporter.scheduleAtFixedRate(
                this::report, REPORT_INTERVAL.toSeconds(), REPORT_INTERVAL.toSeconds(), TimeUnit.SECONDS);
    }

    /** Queues a request to send, returning {@code false} if it was dropped. Never blocks. */
    boolean offer(RelevalClient.Request request) {
        int size = request.size();
        if (size > limits.maxRecordBytes() || !reserve(size)) {
            drop();
            return false;
        }
        try {
            workers.execute(new Send(request, size));
            queued.increment();
            return true;
        } catch (RejectedExecutionException e) {
            retainedBytes.addAndGet(-size);
            drop();
            return false;
        }
    }

    /** Counts a capture that could not be prepared or delivered. */
    void recordFailure(Exception cause) {
        failed.increment();
        // Causes can describe the captured search, so they are only logged on request.
        LOG.debug("Could not capture a query in Releval", cause);
        warnOfLoss();
    }

    Stats stats() {
        return new Stats(queued.sum(), sent.sum(), failed.sum(), dropped.sum(), retainedBytes.get());
    }

    private boolean reserve(int length) {
        long current;
        do {
            current = retainedBytes.get();
            if (length > limits.maxQueueBytes() - current) {
                return false;
            }
        } while (!retainedBytes.compareAndSet(current, current + length));
        return true;
    }

    private void drop() {
        dropped.increment();
        warnOfLoss();
    }

    private void warnOfLoss() {
        long now = System.nanoTime();
        long previous = lastWarningNanos.get();
        if ((previous == 0 || now - previous >= WARNING_INTERVAL.toNanos())
                && lastWarningNanos.compareAndSet(previous, now)) {
            var stats = stats();
            LOG.warn(
                    "Releval capture lost records (failed={}, dropped={}). Check the Releval URL, App Client "
                            + "credentials and queue limits.",
                    stats.failed(),
                    stats.dropped());
        }
    }

    private void report() {
        var stats = stats();
        LOG.info(
                "Releval capture totals: queued={}, sent={}, failed={}, dropped={}, retained_bytes={}",
                stats.queued(),
                stats.sent(),
                stats.failed(),
                stats.dropped(),
                stats.retainedBytes());
    }

    /** Waits briefly for queued requests to be sent, then drops the rest. */
    @Override
    public void close() throws IOException {
        workers.shutdown();
        try {
            workers.awaitTermination(SHUTDOWN_GRACE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            for (Runnable pending : workers.shutdownNow()) {
                if (threadContext.unwrap(pending) instanceof Send send) {
                    send.discard();
                }
            }
            reporter.shutdownNow();
            try {
                client.close();
            } finally {
                report();
            }
        }
    }

    private final class Send implements Runnable {
        private final RelevalClient.Request request;
        private final int size;

        Send(RelevalClient.Request request, int size) {
            this.request = request;
            this.size = size;
        }

        @Override
        public void run() {
            try {
                request.send();
                sent.increment();
            } catch (IOException | RuntimeException e) {
                recordFailure(e);
            } finally {
                release();
            }
        }

        void discard() {
            release();
            drop();
        }

        private void release() {
            retainedBytes.addAndGet(-size);
        }
    }
}
