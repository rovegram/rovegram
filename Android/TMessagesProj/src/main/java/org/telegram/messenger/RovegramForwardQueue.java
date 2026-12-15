package org.telegram.messenger;

import org.telegram.tgnet.RequestDelegate;
import java.util.ArrayDeque;
import java.util.function.Consumer;

/** Account-scoped FIFO, operated exclusively on stageQueue. Original random IDs are retained. */
public final class RovegramForwardQueue {
    private final java.util.function.IntSupplier retries;
    private final java.util.function.IntSupplier interval;

    public RovegramForwardQueue() {
        this(() -> 3, () -> 400);
    }

    public RovegramForwardQueue(java.util.function.IntSupplier retries, java.util.function.IntSupplier interval) {
        this.retries = retries;
        this.interval = interval;
    }

    private final ArrayDeque<Job> pending = new ArrayDeque<>();
    private Job active;
    private boolean cooling;
    private int generation;
    private final java.util.HashMap<Integer, Integer> guids = new java.util.HashMap<>();

    private static final class Job {
        int token, attempts, maxRetries, interval;
        boolean cancelled;
        Consumer<RequestDelegate> send;
        RequestDelegate finish;
    }

    public void enqueue(int token, Consumer<RequestDelegate> send, RequestDelegate finish) {
        Job job = new Job();
        job.token = token;
        job.send = send;
        job.finish = finish;
        job.maxRetries = Math.max(0, Math.min(7, retries.getAsInt()));
        job.interval = Math.max(400, Math.min(5000, interval.getAsInt()));
        pending.addLast(job);
        next();
    }

    private void next() {
        if (active != null || cooling)
            return;
        active = pending.pollFirst();
        if (active != null)
            send(active);
    }

    private void send(Job job) {
        if (job.cancelled) {
            if (active == job)
                active = null;
            next();
            return;
        }
        job.send.accept((response, error) -> {
            if (job.cancelled) {
                if (active == job) {
                    active = null;
                    next();
                }
                return;
            }
            long delay = error == null ? -1 : ForwardRetryPolicy.delay(error.code, error.text, job.attempts);
            if (delay >= 0)
                delay = Math.max(delay, job.interval);
            if (delay >= 0 && job.attempts++ < job.maxRetries) {
                notice(LocaleController.formatString(R.string.RovegramForwardCooling, (delay + 999) / 1000));
                cooling = true;
                int scheduledGeneration = generation;
                Utilities.stageQueue.postRunnable(() -> {
                    if (generation != scheduledGeneration)
                        return;
                    cooling = false;
                    send(job);
                }, delay);
                return;
            }
            // Deliver final results unchanged: SendMessagesHelper owns DB error marks and red retry icons.
            if (error != null)
                notice(LocaleController.getString(R.string.RovegramForwardFailed));
            try {
                if (job.finish != null)
                    job.finish.run(response, error);
            } finally {
                guids.remove(job.token);
                active = null;
                cooling = true;
                int scheduledGeneration = generation;
                Utilities.stageQueue.postRunnable(() -> {
                    if (generation != scheduledGeneration)
                        return;
                    cooling = false;
                    next();
                }, Math.max(delay, job.interval));
            }
        });
    }

    public void cancel(int token) {
        guids.remove(token);
        pending.removeIf(job -> job.token == token);
        if (active != null && active.token == token) {
            active.cancelled = true;
            active = null;
            next();
        }
    }

    public void bind(int token, int guid) {
        if (active != null && active.token == token) {
            guids.put(token, guid);
            return;
        }
        for (Job job : pending)
            if (job.token == token) {
                guids.put(token, guid);
                return;
            }
    }

    public void cancelGuid(int guid) {
        java.util.ArrayList<Integer> tokens = new java.util.ArrayList<>();
        for (java.util.Map.Entry<Integer, Integer> entry : guids.entrySet())
            if (entry.getValue() == guid)
                tokens.add(entry.getKey());
        // Mark all matching jobs before advancing, so a second cancelled job cannot start.
        for (Job job : pending)
            if (tokens.contains(job.token))
                job.cancelled = true;
        pending.removeIf(job -> job.cancelled);
        for (int token : tokens)
            cancel(token);
    }

    public void clear() {
        generation++;
        for (Job job : pending)
            job.cancelled = true;
        pending.clear();
        if (active != null)
            active.cancelled = true;
        active = null;
        cooling = false;
        guids.clear();
    }

    private void notice(String message) {
        AndroidUtilities.runOnUIThread(()
                                               -> android.widget.Toast
                                                          .makeText(ApplicationLoader.applicationContext, message,
                                                                    android.widget.Toast.LENGTH_LONG)
                                                          .show());
    }
}
