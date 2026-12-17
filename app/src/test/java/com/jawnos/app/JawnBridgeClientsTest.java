package com.jawnos.app;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The device bridge's connection threads: a connection that parks or works must
 * not stop another connection from being served.
 *
 * This is the regression that made the phone's bridge go deaf for half a
 * minute: the pool was fixed at eight, a connection holds its thread while the
 * client keeps the socket open, and the manager keeps one per worker, so a few
 * idle sockets plus any slow call filled the pool and every other caller queued
 * behind them. A plain JVM drives it - no Android types here.
 */
public class JawnBridgeClientsTest {

    @Test public void manyParkedConnectionsAllRun() throws Exception {
        JawnBridgeClients clients = new JawnBridgeClients(32);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch running = new CountDownLatch(12);
        try {
            for (int i = 0; i < 12; i++) {
                assertTrue("connection " + i + " was refused",
                        clients.serve(() -> {
                            running.countDown();
                            await(release);
                        }));
            }
            assertTrue("twelve parked connections are all being served at once",
                    running.await(10, TimeUnit.SECONDS));
            CountDownLatch quick = new CountDownLatch(1);
            assertTrue("a thirteenth connection is still accepted", clients.serve(quick::countDown));
            assertTrue("and it is served while the others are parked",
                    quick.await(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            clients.shutdown();
        }
    }

    @Test public void theConnectionLimitIsAnsweredAtOnce() throws Exception {
        JawnBridgeClients clients = new JawnBridgeClients(4);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch running = new CountDownLatch(4);
        try {
            for (int i = 0; i < 4; i++) {
                assertTrue(clients.serve(() -> {
                    running.countDown();
                    await(release);
                }));
            }
            assertTrue(running.await(10, TimeUnit.SECONDS));
            assertFalse("a fifth connection is refused, not queued", clients.serve(() -> { }));
        } finally {
            release.countDown();
            clients.shutdown();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
