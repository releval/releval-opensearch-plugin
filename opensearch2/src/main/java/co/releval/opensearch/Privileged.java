/* SPDX-License-Identifier: Apache-2.0 */
package co.releval.opensearch;

import java.io.IOException;
import java.security.AccessController;
import java.security.PrivilegedAction;
import java.security.PrivilegedActionException;
import java.security.PrivilegedExceptionAction;
import java.util.function.Supplier;

/**
 * Runs network operations with the plugin's own permissions, from {@code plugin-security.policy}.
 *
 * <p>OpenSearch 2 runs plugins under the Java security manager, so code that reaches Releval must not depend on
 * the permissions of whichever OpenSearch thread called it.
 */
@SuppressWarnings("removal")
final class Privileged {
    @FunctionalInterface
    interface IOCallable<T> {
        T call() throws IOException;
    }

    static <T> T call(Supplier<T> action) {
        return AccessController.doPrivileged((PrivilegedAction<T>) action::get);
    }

    static void run(Runnable action) {
        AccessController.doPrivileged((PrivilegedAction<Void>) () -> {
            action.run();
            return null;
        });
    }

    static <T> T callIO(IOCallable<T> action) throws IOException {
        try {
            return AccessController.doPrivileged((PrivilegedExceptionAction<T>) action::call);
        } catch (PrivilegedActionException e) {
            throw (IOException) e.getException();
        }
    }

    private Privileged() {}
}
