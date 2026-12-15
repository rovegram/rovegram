package org.telegram.messenger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** UI-thread, account-owned work queue. Native TranslateController owns messages and caching. */
public final class RovegramChatTranslationQueue {
    public interface Callback {
        void success(String text);
        void error(boolean needsModels, boolean unsupported);
    }
    private static final int MAX_PENDING = 32;
    private static final int MAX_GLOBAL_JOBS = 64, MAX_GLOBAL_BYTES = 4 * 1024 * 1024;
    private static int globalJobs, globalBytes, nextQueueId;
    private static final LinkedHashMap<String, String> unsupported = new LinkedHashMap<>();
    private final int queueId = ++nextQueueId;
    private final int account;
    private final int maxPending;
    private final HashMap<String, Job> jobs = new HashMap<>();
    private final ArrayDeque<Job> pending = new ArrayDeque<>();
    private int running;
    private boolean cancelling;

    private static final class Job {
        String key, text, source, target;
        long dialogId;
        Callback callback;
        RovegramLocalTranslator request;
        boolean started;
        int bytes;
    }

    public RovegramChatTranslationQueue(int account) {
        this(account, MAX_PENDING);
    }

    /** Dedicated batch owners can reserve up to the shared job limit without self-eviction. */
    RovegramChatTranslationQueue(int account, int maxPending) {
        if (maxPending < 1 || maxPending > MAX_GLOBAL_JOBS)
            throw new IllegalArgumentException("Invalid pending limit");
        this.account = account;
        this.maxPending = maxPending;
    }

    public boolean contains(long dialogId, int messageId) {
        return jobs.containsKey(dialogId + ":" + messageId);
    }

    public void enqueue(long dialogId, int messageId, String text, String source, String target, Callback callback) {
        if (text == null || text.isEmpty() || text.length() > 32768) {
            callback.error(false, true);
            return;
        }
        String key = dialogId + ":" + messageId;
        String failureKey = queueId + ":" + key;
        String rejected = unsupported.get(failureKey);
        if (rejected != null && rejected.equals(signature(text, source, target)))
            return;
        unsupported.remove(failureKey);
        Job old = jobs.get(key);
        if (old != null && Objects.equals(old.text, text) && Objects.equals(old.source, source) &&
            Objects.equals(old.target, target))
            return;
        if (old != null)
            remove(old);
        // Prefer messages most recently bound on screen; never load the entire chat history.
        if (pending.size() >= maxPending) {
            Job evicted = pending.pollFirst();
            if (evicted != null)
                remove(evicted);
        }
        int bytes = 512 + text.length() * 2;
        // Bound retained input across every logged-in account, not just each individual controller.
        if (globalJobs >= MAX_GLOBAL_JOBS || globalBytes + bytes > MAX_GLOBAL_BYTES) {
            // The owner must settle loading immediately; there is no SDK work to wait for.
            callback.error(false, false);
            return;
        }
        Job job = new Job();
        job.key = key;
        job.dialogId = dialogId;
        job.text = text;
        job.source = source;
        job.target = target;
        job.callback = callback;
        job.bytes = bytes;
        globalJobs++;
        globalBytes += bytes;
        jobs.put(key, job);
        pending.addLast(job);
        drain();
    }

    private void drain() {
        // The shared adapter owns the device cap and serial model preparation/download gate.
        if (cancelling || running >= RovegramLocalTranslator.maxConcurrency() || pending.isEmpty())
            return;
        Job job = pending.removeLast();
        job.started = true;
        running++;
        job.request = RovegramLocalTranslator.start(account, job.text, job.source, job.target,
                                                  new RovegramLocalTranslator.Callback() {
                                                      @Override
                                                      public void stage(RovegramLocalTranslator.Stage stage) {
                                                          if (stage == RovegramLocalTranslator.Stage.NEEDS_MODELS)
                                                              finish(job, null, true, false);
                                                      }
                                                      @Override
                                                      public void success(String text) {
                                                          finish(job, text, false, false);
                                                      }
                                                      @Override
                                                      public void error(boolean unsupported) {
                                                          finish(job, null, false, unsupported);
                                                      }
                                                  });
        drain();
    }

    private void finish(Job job, String text, boolean needsModels, boolean unsupported) {
        if (jobs.get(job.key) != job)
            return;
        Callback callback = job.callback;
        remove(job);
        if (unsupported) {
            this.unsupported.put(queueId + ":" + job.key, signature(job.text, job.source, job.target));
            if (this.unsupported.size() > 128)
                this.unsupported.remove(this.unsupported.keySet().iterator().next());
        }
        if (text != null)
            callback.success(text);
        else
            callback.error(needsModels, unsupported);
        drain();
    }

    private void remove(Job job) {
        if (jobs.get(job.key) != job)
            return;
        jobs.remove(job.key);
        globalJobs--;
        globalBytes -= job.bytes;
        pending.remove(job);
        if (job.request != null)
            job.request.cancel();
        if (job.started)
            running--;
        job.callback = null;
    }

    public void cancel(long dialogId) {
        cancelling = true;
        for (Job job : new ArrayList<>(jobs.values()))
            if (job.dialogId == dialogId)
                remove(job);
        clearFailures(queueId + ":" + dialogId + ":");
        cancelling = false;
        drain();
    }

    public void cancel(long dialogId, int messageId) {
        unsupported.remove(queueId + ":" + dialogId + ":" + messageId);
        Job job = jobs.get(dialogId + ":" + messageId);
        if (job != null)
            remove(job);
        drain();
    }

    public void cancelAll() {
        cancelling = true;
        for (Job job : new ArrayList<>(jobs.values()))
            remove(job);
        clearFailures(queueId + ":");
        cancelling = false;
    }

    private static void clearFailures(String prefix) {
        for (String key : new ArrayList<>(unsupported.keySet()))
            if (key.startsWith(prefix))
                unsupported.remove(key);
    }

    private static String signature(String text, String source, String target) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    (source + ":" + target + ":" + text).getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte b : digest)
                result.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
