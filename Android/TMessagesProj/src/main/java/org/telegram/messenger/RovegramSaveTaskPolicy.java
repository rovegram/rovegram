package org.telegram.messenger;

/**
 * Per-save state and worker lease. Pausing invalidates callbacks without
 * releasing a running worker.
 */
public final class RovegramSaveTaskPolicy {
    public enum State { QUEUED, DOWNLOADING, SAVING, PAUSED, FAILED, SAVED, CANCELLED }

    private State state;
    private long generation;
    private long workerToken;
    private boolean inFlight;

    public RovegramSaveTaskPolicy() {
        state = State.QUEUED;
    }

    /**
     * Restored unfinished work stays paused until the user explicitly resumes
     * it.
     */
    public RovegramSaveTaskPolicy(State restored) {
        if (restored == null) {
            throw new IllegalArgumentException("Missing save state");
        }
        state = restored == State.QUEUED || restored == State.DOWNLOADING || restored == State.SAVING ? State.PAUSED
                                                                                                      : restored;
    }

    public synchronized State state() {
        return state;
    }

    public synchronized boolean inFlight() {
        return inFlight;
    }

    public synchronized long begin() {
        if (state != State.QUEUED || inFlight) {
            return 0;
        }
        state = State.DOWNLOADING;
        inFlight = true;
        workerToken = ++generation;
        return workerToken;
    }

    public synchronized boolean current(long token) {
        return inFlight && workerToken == token && generation == token &&
                (state == State.DOWNLOADING || state == State.SAVING);
    }

    // Competes with saving() under the same lock. Never interrupt a commit.
    public synchronized boolean pause() {
        if (state != State.QUEUED && state != State.DOWNLOADING) {
            return false;
        }
        state = State.PAUSED;
        generation++;
        return true;
    }

    public synchronized void resume() {
        if (state == State.PAUSED || state == State.FAILED) {
            state = State.QUEUED;
        }
    }

    public synchronized void cancel() {
        if (state != State.SAVED && state != State.CANCELLED) {
            state = State.CANCELLED;
            generation++;
        }
    }

    public synchronized boolean saving(long token) {
        if (!current(token) || state != State.DOWNLOADING) {
            return false;
        }
        state = State.SAVING;
        return true;
    }

    /**
     * A stale worker may release its own lease, but cannot change the user's
     * paused/resumed state.
     */
    public synchronized boolean finish(long token, boolean success) {
        if (!inFlight || workerToken != token) {
            return false;
        }
        boolean accepted = current(token);
        inFlight = false;
        if (accepted) {
            state = success ? State.SAVED : State.FAILED;
        }
        return accepted;
    }
}
