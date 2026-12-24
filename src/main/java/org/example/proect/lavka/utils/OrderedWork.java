package org.example.proect.lavka.utils;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.MDC;

/**
 * Single producer. Only computations run on workers. Results and any side effects
 * are consumed in submission order by the caller, with a bounded lookahead.
 * Drain explicitly on success; close discards pending results on failure.
 */
public final class OrderedWork implements AutoCloseable {
    /**
     * Only one request per singleton service gets extra workers. Concurrent requests
     * continue inline; this is a capacity limit, not a business lock or a job queue.
     */
    public static final class Lane {
        private final String name;
        private final int workers;
        private final AtomicBoolean busy = new AtomicBoolean();

        public Lane(String name, int workers, int maxWorkers) {
            if (workers < 1 || workers > maxWorkers) throw new IllegalArgumentException("Invalid workers: " + name);
            this.name = name;
            this.workers = workers;
        }

        public <R> R run(Function<OrderedWork, R> task) {
            boolean extra = workers > 1 && busy.compareAndSet(false, true);
            try (var work = new OrderedWork(name, extra ? workers : 1, () -> {})) {
                R result = task.apply(work);
                work.drain();
                return result;
            } finally {
                if (extra) busy.set(false);
            }
        }
    }

    private final ExecutorService pool;
    private final int window;
    private final long waitSeconds;
    private final Deque<Future<Runnable>> pending = new ArrayDeque<>();
    private final CopyOnWriteArrayList<Thread> threads = new CopyOnWriteArrayList<>();

    public OrderedWork(String name, int workers, Runnable onWorkerExit) {
        this(name, workers, onWorkerExit, 0);
    }

    public OrderedWork(String name, int workers, Runnable onWorkerExit, long waitSeconds) {
        if (workers < 1) throw new IllegalArgumentException("Expected at least one worker");
        if (waitSeconds < 0) throw new IllegalArgumentException("Negative wait");
        this.waitSeconds = waitSeconds;
        window = workers * 2;
        pool = workers == 1 ? null : Executors.newFixedThreadPool(workers, worker -> {
            Thread thread = new Thread(() -> {
                try {
                    worker.run();
                } finally {
                    onWorkerExit.run();
                }
            }, name + "-" + (threads.size() + 1));
            thread.setDaemon(true);
            threads.add(thread);
            return thread;
        });
    }

    public <T> void submit(Supplier<T> read, Consumer<T> apply) {
        if (pool == null) {
            apply.accept(read.get());
            return;
        }
        if (pending.size() >= window) consumeNext();
        var context = MDC.getCopyOfContextMap();
        pending.addLast(pool.submit(() -> {
            try {
                if (context == null) MDC.clear(); else MDC.setContextMap(context);
                T result = read.get();
                return () -> apply.accept(result);
            } finally {
                MDC.clear();
            }
        }));
    }

    public <T, R> List<R> map(List<T> input, Function<T, R> transform) {
        List<R> results = new ArrayList<>(input.size());
        for (T value : input) submit(() -> transform.apply(value), results::add);
        drain();
        return results;
    }

    private void consumeNext() {
        try {
            Future<Runnable> next = pending.getFirst();
            Runnable apply = waitSeconds == 0 ? next.get() : next.get(waitSeconds, TimeUnit.SECONDS);
            pending.removeFirst();
            apply.run();
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("Timed out waiting for ordered result", timeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting snapshot result", interrupted);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failed.getCause() instanceof Error error) throw error;
            throw new IllegalStateException("Snapshot worker failed", failed.getCause());
        }
    }

    public void drain() {
        while (!pending.isEmpty()) consumeNext();
    }

    @Override public void close() {
        if (pool == null) return;
        if (pending.isEmpty() && !Thread.currentThread().isInterrupted()) pool.shutdown();
        else pool.shutdownNow();
        pending.clear();
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try {
            // awaitTermination can return before the thread's finally closes its JDBC session.
            for (Thread thread : threads) {
                TimeUnit.NANOSECONDS.timedJoin(thread, deadline - System.nanoTime());
                if (thread.isAlive()) throw new IllegalStateException("Snapshot worker did not stop in time");
            }
        } catch (InterruptedException stopped) {
            interrupted = true;
            throw new IllegalStateException("Interrupted while stopping snapshot workers", stopped);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
