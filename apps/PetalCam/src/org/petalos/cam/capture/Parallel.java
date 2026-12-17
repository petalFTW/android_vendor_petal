/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Splits per-row image work across the phone's cores. Every stage that
 * walks a whole photo (merge, colour cleanup, night tone, sharpen) runs
 * through here instead of on one thread.
 */
public final class Parallel {

    /** A slice of rows [from, to). */
    public interface Rows {
        void run(int from, int to) throws Exception;
    }

    private static final int THREADS =
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
    private static final ExecutorService POOL = Executors.newFixedThreadPool(THREADS, r -> {
        Thread t = new Thread(r, "PetalCamWork");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY);
        return t;
    });

    private Parallel() {
    }

    public static int threads() {
        return THREADS;
    }

    /** Runs body over [0, n) in chunks of about {@code chunk} rows, waits for all. */
    public static void rows(int n, int chunk, Rows body) {
        if (n <= 0) {
            return;
        }
        chunk = Math.max(1, chunk);
        if (n <= chunk) {
            try {
                body.run(0, n);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return;
        }
        List<Future<?>> jobs = new ArrayList<>();
        for (int s = 0; s < n; s += chunk) {
            final int from = s;
            final int to = Math.min(n, s + chunk);
            jobs.add(POOL.submit(() -> {
                body.run(from, to);
                return null;
            }));
        }
        RuntimeException first = null;
        for (Future<?> f : jobs) {
            try {
                f.get();
            } catch (Exception e) {
                if (first == null) {
                    first = new RuntimeException(e.getCause() != null ? e.getCause() : e);
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }
}
