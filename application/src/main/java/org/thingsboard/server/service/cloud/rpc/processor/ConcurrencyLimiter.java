// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.service.cloud.rpc.processor;

import com.google.common.base.Preconditions;
import com.google.common.util.concurrent.AsyncCallable;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

// Runs async tasks with at most maxInFlight of them in flight at a time; the others wait in a queue
final class ConcurrencyLimiter {

    private final int maxInFlight;
    private final Queue<Runnable> pending = new ConcurrentLinkedQueue<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicBoolean starting = new AtomicBoolean();

    ConcurrencyLimiter(int maxInFlight) {
        Preconditions.checkArgument(maxInFlight > 0, "maxInFlight must be positive: %s", maxInFlight);
        this.maxInFlight = maxInFlight;
    }

    <T> ListenableFuture<T> submit(AsyncCallable<T> task) {
        SettableFuture<T> result = SettableFuture.create();
        pending.add(() -> {
            ListenableFuture<T> future = Futures.submitAsync(task, MoreExecutors.directExecutor());
            future.addListener(() -> {
                inFlight.decrementAndGet();
                startPending();
            }, MoreExecutors.directExecutor());
            result.setFuture(future);
        });
        startPending();
        return result;
    }

    private void startPending() {
        // one thread at a time starts the pending tasks, so a task that completes at once does not start the next one recursively
        while (starting.compareAndSet(false, true)) {
            try {
                while (inFlight.get() < maxInFlight) {
                    Runnable task = pending.poll();
                    if (task == null) {
                        break;
                    }
                    inFlight.incrementAndGet();
                    task.run();
                }
            } finally {
                starting.set(false);
            }
            // a task may have completed or been queued by another thread before the flag was cleared
            if (pending.isEmpty() || inFlight.get() >= maxInFlight) {
                return;
            }
        }
    }

}
