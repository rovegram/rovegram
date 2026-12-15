package org.telegram.messenger;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Bounded FIFO shared by all save batches of an account, independent of Android UI. */
public final class RovegramSaveScheduler {
    private static final AccountState<RovegramSaveScheduler> accounts = new AccountState<>();
    private static final Executor workers = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "RovegramMediaSave");
        thread.setDaemon(true);
        return thread;
    });
    private final Executor executor;
    private final ArrayDeque<Runnable> pending = new ArrayDeque<>();
    private int limit, running;

    public RovegramSaveScheduler(Executor executor, int limit) {
        this.executor = executor;
        this.limit = Math.max(1, Math.min(9, limit));
    }

    public static synchronized RovegramSaveScheduler forAccount(int account, int limit) {
        RovegramSaveScheduler scheduler = accounts.get(account);
        if (scheduler == null)
            accounts.set(account, scheduler = new RovegramSaveScheduler(workers, limit));
        scheduler.setLimit(limit);
        return scheduler;
    }

    public static synchronized void update(int account, int limit) {
        RovegramSaveScheduler scheduler = accounts.get(account);
        if (scheduler != null)
            scheduler.setLimit(limit);
    }

    public synchronized void submit(Runnable task) {
        pending.addLast(task);
        drain();
    }

    public synchronized void setLimit(int value) {
        limit = Math.max(1, Math.min(9, value));
        drain();
    }

    private void drain() {
        while (running < limit && !pending.isEmpty()) {
            Runnable task = pending.removeFirst();
            running++;
            try {
                executor.execute(() -> {
                    try {
                        task.run();
                    } finally {
                        synchronized (this) {
                            running--;
                            drain();
                        }
                    }
                });
            } catch (RuntimeException error) {
                running--;
                throw error;
            }
        }
    }
}
