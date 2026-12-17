package com.jawnos.app;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * The device bridge's connection threads.
 *
 * A connection is served on its own thread and that thread waits for the next
 * request on it, so a client that keeps its socket open - the manager does, one
 * per worker - parks a thread for as long as it stays connected. A fixed pool
 * therefore caps how many clients can be *connected*, not how many are busy: a
 * handful of idle sockets plus any long call filled the old eight threads and
 * every other caller then waited for a thread to free (observed on the phone as
 * ten lost calls in a row, then a burst of answers).
 *
 * So the pool grows with the connections instead of capping them, and a permit
 * caps the connections themselves. A refused connection is closed rather than
 * queued: a caller that gets no thread learns at once that the bridge is full,
 * which is the same answer a timeout gives it, only faster.
 *
 * No Android types here: {@code JawnBridgeClientsTest} drives it on a plain
 * JVM and pins that a busy or parked connection does not stop the next one.
 */
final class JawnBridgeClients {

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Semaphore permits;

    JawnBridgeClients(int maxConnections) {
        permits = new Semaphore(maxConnections > 0 ? maxConnections : 1);
    }

    /**
     * Serve one connection on its own thread. False when the bridge is already
     * at its connection limit; the caller closes the socket, and the thread is
     * released when the connection ends.
     */
    boolean serve(Runnable connection) {
        if (connection == null) return false;
        if (!permits.tryAcquire()) return false;
        try {
            pool.execute(() -> {
                try {
                    connection.run();
                } finally {
                    permits.release();
                }
            });
        } catch (Throwable gone) {
            // The executor refused it (shutdown): give the permit back.
            permits.release();
            return false;
        }
        return true;
    }

    void shutdown() {
        pool.shutdownNow();
    }
}
