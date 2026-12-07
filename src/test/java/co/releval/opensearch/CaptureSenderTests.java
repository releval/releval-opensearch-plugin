/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import static org.assertj.core.api.Assertions.assertThat;

import co.releval.opensearch.CaptureSender.Limits;
import co.releval.opensearch.CaptureSender.Stats;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.opensearch.common.settings.Settings;

class CaptureSenderTests {
    @Test
    void dropsRequestsBeyondItsLimitsWithoutWaitingToSend() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var sender = new CaptureSender(Settings.EMPTY, new Limits(1, 1, 10, 5), () -> {})) {
            assertThat(sender.offer(request(4, () -> {
                        started.countDown();
                        await(release);
                    })))
                    .isTrue();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(sender.offer(request(4, () -> {})))
                    .as("queued behind the request in flight")
                    .isTrue();

            assertThat(sender.offer(request(1, () -> {}))).as("queue full").isFalse();
            assertThat(sender.offer(request(6, () -> {})))
                    .as("request too large")
                    .isFalse();

            assertThat(sender.stats()).isEqualTo(new Stats(2, 0, 0, 2, 8));
            release.countDown();
        } finally {
            release.countDown();
        }
    }

    @Test
    void dropsRequestsThatWouldExceedTheByteBudget() throws Exception {
        var release = new CountDownLatch(1);
        try (var sender = new CaptureSender(Settings.EMPTY, new Limits(1, 10, 10, 10), () -> {})) {
            assertThat(sender.offer(request(6, () -> await(release)))).isTrue();
            assertThat(sender.offer(request(5, () -> {}))).isFalse();
            assertThat(sender.offer(request(4, () -> {}))).isTrue();

            assertThat(sender.stats().retainedBytes()).isEqualTo(10);
            release.countDown();
        } finally {
            release.countDown();
        }
    }

    @Test
    void countsFailedRequestsWithoutRetrying() throws Exception {
        var attempts = new CountDownLatch(2);
        var sender = new CaptureSender(Settings.EMPTY, new Limits(1, 1, 20, 10), () -> {});

        assertThat(sender.offer(request(4, () -> {
                    attempts.countDown();
                    throw new IOException("Releval is unavailable");
                })))
                .isTrue();
        assertThat(attempts.await(500, TimeUnit.MILLISECONDS)).as("retried").isFalse();
        sender.close();

        assertThat(sender.stats()).isEqualTo(new Stats(1, 0, 1, 0, 0));
        assertThat(sender.offer(request(4, () -> {})))
                .as("accepted after close")
                .isFalse();
        assertThat(sender.stats().retainedBytes()).isZero();
    }

    @Test
    void closesItsClient() throws IOException {
        var closed = new CountDownLatch(1);

        new CaptureSender(Settings.EMPTY, new Limits(1, 1, 10, 10), closed::countDown).close();

        assertThat(closed.getCount()).isZero();
    }

    @FunctionalInterface
    private interface Send {
        void send() throws IOException;
    }

    private static RelevalClient.Request request(int size, Send send) {
        return new RelevalClient.Request() {
            @Override
            public int size() {
                return size;
            }

            @Override
            public void send() throws IOException {
                send.send();
            }
        };
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
