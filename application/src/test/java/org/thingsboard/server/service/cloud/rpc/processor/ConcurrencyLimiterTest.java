// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.service.cloud.rpc.processor;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ConcurrencyLimiterTest {

    @Test
    public void testTasksStartInSubmissionOrderWithinTheLimit() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(2);
        List<Integer> started = new CopyOnWriteArrayList<>();
        List<SettableFuture<Integer>> taskFutures = new ArrayList<>();
        List<ListenableFuture<Integer>> results = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            int task = i;
            SettableFuture<Integer> taskFuture = SettableFuture.create();
            taskFutures.add(taskFuture);
            results.add(limiter.submit(() -> {
                started.add(task);
                return taskFuture;
            }));
        }
        assertThat(started).containsExactly(0, 1);

        taskFutures.get(1).set(1);
        assertThat(started).containsExactly(0, 1, 2);
        taskFutures.get(0).set(0);
        assertThat(started).containsExactly(0, 1, 2, 3);
        for (int i = 2; i < 5; i++) {
            taskFutures.get(i).set(i);
        }

        assertThat(started).containsExactly(0, 1, 2, 3, 4);
        assertThat(Futures.allAsList(results).get()).containsExactly(0, 1, 2, 3, 4);
    }

    @Test
    public void testSlotIsReleasedWhenTaskFails() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(1);

        ListenableFuture<Void> failed = limiter.submit(() -> Futures.immediateFailedFuture(new IllegalStateException("task failed")));
        ListenableFuture<String> next = limiter.submit(() -> Futures.immediateFuture("next"));

        assertThatThrownBy(failed::get).isInstanceOf(ExecutionException.class).hasMessageContaining("task failed");
        assertThat(next.get()).isEqualTo("next");
    }

    @Test
    public void testSlotIsReleasedWhenTaskThrowsSynchronously() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(1);

        ListenableFuture<Void> failed = limiter.submit(() -> {
            throw new IllegalStateException("task threw");
        });
        ListenableFuture<String> next = limiter.submit(() -> Futures.immediateFuture("next"));

        assertThatThrownBy(failed::get).isInstanceOf(ExecutionException.class).hasMessageContaining("task threw");
        assertThat(next.get()).isEqualTo("next");
    }

    @Test
    public void testTasksThatCompleteAtOnceDoNotStartTheNextOneRecursively() throws Exception {
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(1);
        SettableFuture<Void> blocker = SettableFuture.create();
        limiter.submit(() -> blocker);
        int taskCount = 100_000;
        AtomicInteger completed = new AtomicInteger();
        List<ListenableFuture<Void>> results = new ArrayList<>(taskCount);
        for (int i = 0; i < taskCount; i++) {
            results.add(limiter.submit(() -> {
                completed.incrementAndGet();
                return Futures.immediateVoidFuture();
            }));
        }
        assertThat(completed.get()).isZero();

        blocker.set(null);

        Futures.allAsList(results).get();
        assertThat(completed.get()).isEqualTo(taskCount);
    }

    @Test
    public void testLimitHoldsWhenTasksAreSubmittedAndCompletedOnManyThreads() throws Exception {
        int maxInFlight = 3;
        ConcurrencyLimiter limiter = new ConcurrencyLimiter(maxInFlight);
        ExecutorService submitters = Executors.newFixedThreadPool(8);
        ExecutorService completers = Executors.newFixedThreadPool(8);
        try {
            AtomicInteger inFlight = new AtomicInteger();
            AtomicInteger maxObserved = new AtomicInteger();
            List<SettableFuture<ListenableFuture<Void>>> submitted = new ArrayList<>();
            for (int i = 0; i < 2000; i++) {
                SettableFuture<ListenableFuture<Void>> submission = SettableFuture.create();
                submitted.add(submission);
                submitters.execute(() -> submission.set(limiter.submit(() -> {
                    maxObserved.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    SettableFuture<Void> taskFuture = SettableFuture.create();
                    completers.execute(() -> {
                        try {
                            TimeUnit.MICROSECONDS.sleep(ThreadLocalRandom.current().nextInt(100));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        inFlight.decrementAndGet();
                        taskFuture.set(null);
                    });
                    return taskFuture;
                })));
            }
            List<ListenableFuture<Void>> results = new ArrayList<>();
            for (SettableFuture<ListenableFuture<Void>> submission : submitted) {
                results.add(submission.get(30, TimeUnit.SECONDS));
            }

            Futures.allAsList(results).get(30, TimeUnit.SECONDS);
            assertThat(maxObserved.get()).isLessThanOrEqualTo(maxInFlight);
        } finally {
            submitters.shutdownNow();
            completers.shutdownNow();
        }
    }

    @Test
    public void testLimitMustBePositive() {
        assertThatThrownBy(() -> new ConcurrencyLimiter(0)).isInstanceOf(IllegalArgumentException.class);
    }

}
