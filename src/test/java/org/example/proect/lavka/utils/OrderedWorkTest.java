package org.example.proect.lavka.utils;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class OrderedWorkTest {
    @Test void secondCallerRunsInlineAndFailureReleasesExtraCapacity() {
        var lane = new OrderedWork.Lane("test", 2, 4);
        Thread owner = Thread.currentThread();
        var threads = new ArrayList<Thread>();
        assertThatThrownBy(() -> lane.run(first -> {
            lane.run(second -> {
                second.submit(Thread::currentThread, threads::add);
                return null;
            });
            throw new IllegalStateException("synthetic");
        })).hasMessage("synthetic");
        lane.run(next -> {
            next.submit(Thread::currentThread, threads::add);
            return null;
        });
        assertThat(threads.get(0)).isSameAs(owner);
        assertThat(threads.get(1)).isNotSameAs(owner);
    }

    @Test void timedOutFirstResultDoesNotPublishAnythingAndStopsWorkers() {
        var blocked = new CountDownLatch(1);
        var cleanup = new AtomicInteger();
        var accepted = new ArrayList<Integer>();
        assertThatThrownBy(() -> {
            try (var work = new OrderedWork("test", 2, cleanup::incrementAndGet, 1)) {
                work.submit(() -> {
                    try {
                        blocked.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                    return 1;
                }, accepted::add);
                work.submit(() -> 2, accepted::add);
                work.drain();
            }
        }).hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(accepted).isEmpty();
        assertThat(cleanup.get()).isEqualTo(2);
    }

    @Test void slowFirstStillPublishesInOrderWithinBoundedWindow() {
        var values = new ArrayList<Integer>();
        var started = new CountDownLatch(4);
        var closed = new AtomicInteger();
        var caller = Thread.currentThread();
        try (var work = new OrderedWork("test", 4, closed::incrementAndGet)) {
            for (int i = 0; i < 10_000; i++) {
                int id = i;
                work.submit(() -> {
                    if (id < 4) {
                        started.countDown();
                        try {
                            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException ex) {
                            throw new AssertionError(ex);
                        }
                    }
                    return id;
                }, value -> {
                    assertThat(Thread.currentThread()).isSameAs(caller);
                    assertThat(value).isEqualTo(values.size());
                    values.add(value);
                });
                assertThat(i + 1 - values.size()).isLessThanOrEqualTo(8);
            }
            work.drain();
        }
        assertThat(values).hasSize(10_000);
        assertThat(closed.get()).isEqualTo(4);
    }

    @Test void workerFailureIsPropagatedAndLaterResultsDiscarded() {
        var accepted = new ArrayList<Integer>();
        var failure = new IllegalStateException("test failure");
        assertThatThrownBy(() -> {
            try (var work = new OrderedWork("test", 2, () -> {})) {
                work.submit(() -> 1, accepted::add);
                work.<Integer>submit(() -> { throw failure; }, accepted::add);
                work.submit(() -> 3, accepted::add);
                work.drain();
            }
        }).isSameAs(failure);
        assertThat(accepted).containsExactly(1);
    }
}
