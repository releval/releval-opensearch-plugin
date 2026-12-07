/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.util.function.Supplier;
import org.opensearch.secure_sm.AccessController;

/**
 * Runs network operations with the plugin's own permissions, from {@code plugin-security.policy}.
 *
 * <p>OpenSearch 3 replaces the Java security manager with an agent that checks network access against the
 * permissions of every caller on the stack, stopping at OpenSearch's {@code AccessController}.
 */
final class Privileged {
    @FunctionalInterface
    interface IOCallable<T> {
        T call() throws IOException;
    }

    static <T> T call(Supplier<T> action) {
        return AccessController.doPrivileged(action);
    }

    static void run(Runnable action) {
        AccessController.doPrivileged(action);
    }

    static <T> T callIO(IOCallable<T> action) throws IOException {
        return AccessController.doPrivilegedChecked(action::call);
    }

    private Privileged() {}
}
