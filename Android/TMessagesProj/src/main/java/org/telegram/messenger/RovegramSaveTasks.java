package org.telegram.messenger;

import android.net.Uri;
import android.os.SystemClock;
import android.util.Base64;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;

/**
 * Account-owned save intentions. FileLoader remains the owner of network
 * transfers and partial files.
 * Public queue/query methods run on the UI thread. Only Task's worker bridge
 * crosses threads; policy tokens, not presentation objects, authorize results.
 */
public final class RovegramSaveTasks {
    public interface Runner {
        boolean run(Task task) throws Exception;
    }

    public interface Completion {
        void complete(boolean saved, boolean failed);
    }

    private static final String PREF = "rove_save_tasks_v1";
    private static final int SCHEMA = 1;
    private static final AccountState<Queue> accounts = new AccountState<>();

    private static final class Entry {
        MessageObject message;
        MessageObject presentation;
        Uri directory;
        RovegramSaveTaskPolicy policy = new RovegramSaveTaskPolicy();
        Runner runner;
        Completion completion;
        volatile Runnable stop;
        volatile Uri output;
        final java.util.Set<String> files = java.util.concurrent.ConcurrentHashMap.newKeySet();
        boolean reported;
        boolean viewed;
        long completedAt;
        int retryAttempts;
        long retryAt;
        Runnable retryWake;
    }

    private static final class Queue {
        final int account;
        final long owner;
        final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();
        // Keep unreadable records intact during a save.
        final JSONArray unreadable = new JSONArray();
        boolean cancelling;
        boolean persistenceScheduled;
        boolean persistenceBlocked;
        NotificationCenter.NotificationCenterDelegate logout;

        Queue(int account) {
            this.account = account;
            owner = UserConfig.getInstance(account).getClientUserId();
        }
    }

    /**
     * A generation-scoped worker. Pause releases its download wait rather than
     * blocking a thread.
     */
    public static final class Task {
        private final Queue queue;
        private final Entry entry;
        private final long token;
        private boolean retryable = true;

        private Task(Queue queue, Entry entry, long token) {
            this.queue = queue;
            this.entry = entry;
            this.token = token;
        }

        public boolean stopped() {
            return !entry.policy.current(token) ||
                    UserConfig.getInstance(queue.account).getClientUserId() != queue.owner;
        }

        public void onStop(Runnable stop) {
            entry.stop = stop;
            if (stopped())
                AndroidUtilities.runOnUIThread(stop);
        }

        public boolean saving() {
            boolean accepted = !stopped() && entry.policy.saving(token);
            if (accepted)
                AndroidUtilities.runOnUIThread(() -> changed(queue));
            return accepted;
        }

        /** Invalid input and permanent export errors must not trigger network retries. */
        public void noRetry() {
            retryable = false;
        }

        public void pause() {
            AndroidUtilities.runOnUIThread(() -> {
                if (!entry.policy.current(token))
                    return;
                RovegramSaveTasks.pause(entry);
                changed(queue);
            });
        }

        public void savedTo(Uri uri) {
            if (!stopped())
                entry.output = uri;
        }

        public void trackDownload(String name) {
            entry.files.add(name);
        }

        public boolean mayCancel(String name) {
            if (UserConfig.getInstance(queue.account).getClientUserId() != queue.owner)
                return false;
            for (Entry other : queue.entries.values()) {
                if (other != entry && other.policy.inFlight() && other.files.contains(name) &&
                    (other.policy.state() == RovegramSaveTaskPolicy.State.DOWNLOADING ||
                     other.policy.state() == RovegramSaveTaskPolicy.State.SAVING))
                    return false;
            }
            return true;
        }
    }

    private RovegramSaveTasks() {}

    private static String key(MessageObject message) {
        TLRPC.Document quality = message.qualityToSave;
        return message.getDialogId() + ":" + message.getId() + ":" + (quality == null ? 0 : quality.id);
    }

    private static Queue queue(int account) {
        Queue queue = accounts.get(account);
        long owner = UserConfig.getInstance(account).getClientUserId();
        if (queue != null && queue.owner == owner)
            return queue;
        if (queue != null) {
            NotificationCenter.getInstance(account).removeObserver(queue.logout, NotificationCenter.appDidLogout);
            for (Entry entry : queue.entries.values()) {
                clearRetry(entry);
                entry.policy.cancel();
                if (entry.stop != null)
                    entry.stop.run();
            }
        }
        queue = new Queue(account);
        accounts.set(account, queue);
        restore(queue);
        final Queue owned = queue;
        queue.logout = (id, a, args) -> {
            if (accounts.get(account) != owned)
                return;
            owned.cancelling = true;
            for (Entry entry : new ArrayList<>(owned.entries.values()))
                cancel(owned, entry);
            owned.entries.clear();
            MessagesController.getMainSettings(account).edit().remove(PREF).remove(PREF + "_recovery").apply();
            changed(owned);
        };
        NotificationCenter.getInstance(account).addObserver(queue.logout, NotificationCenter.appDidLogout);
        return queue;
    }

    public static void add(int account, MessageObject message, Uri directory, boolean attach, Runner runner,
                           Completion completion) {
        Queue queue = queue(account);
        if (queue.owner == 0 || !UserConfig.getInstance(account).isClientActivated()) {
            completion.complete(false, false);
            return;
        }
        Entry entry = queue.entries.get(key(message));
        if (entry != null && entry.policy.state() == RovegramSaveTaskPolicy.State.SAVED &&
            !java.util.Objects.equals(entry.directory, directory))
            entry = null;
        if (entry != null) {
            RovegramSaveTaskPolicy.State state = entry.policy.state();
            // A new selection replaces only this paused intention. Its previous
            // worker still owns its slot until finish() releases the stale token.
            if (!attach && state == RovegramSaveTaskPolicy.State.PAUSED) {
                report(entry, false, false);
            } else if (entry.policy.inFlight() || state == RovegramSaveTaskPolicy.State.SAVED ||
                       state == RovegramSaveTaskPolicy.State.PAUSED ||
                       (state == RovegramSaveTaskPolicy.State.QUEUED && (!attach || entry.runner != null))) {
                completion.complete(false, false);
                return;
            }
        }
        if (entry == null || entry.policy.state() == RovegramSaveTaskPolicy.State.CANCELLED) {
            entry = new Entry();
            queue.entries.put(key(message), entry);
        }
        entry.message = message;
        entry.directory = directory;
        entry.presentation = null;
        clearRetry(entry);
        entry.retryAttempts = 0;
        entry.policy.resume();
        entry.runner = runner;
        entry.completion = completion;
        entry.reported = false;
        changed(queue);
    }

    public static void start(int account) {
        pump(queue(account));
    }

    private static void pump(Queue queue) {
        if (accounts.get(queue.account) != queue || queue.cancelling ||
            UserConfig.getInstance(queue.account).getClientUserId() != queue.owner)
            return;
        int budget = RovegramSettings.get(queue.account, RovegramSettings.DOWNLOADS);
        int active = 0;
        for (Entry entry : queue.entries.values())
            if (entry.policy.inFlight())
                active++;
        for (Entry entry : new ArrayList<>(queue.entries.values())) {
            if (active >= budget)
                break;
            if (entry.runner == null || entry.policy.state() != RovegramSaveTaskPolicy.State.QUEUED)
                continue;
            if (entry.retryAt > SystemClock.elapsedRealtime())
                continue;
            long token = entry.policy.begin();
            if (token == 0)
                continue;
            clearRetry(entry);
            active++;
            final Entry owned = entry;
            final Runner runner = entry.runner;
            Task task = new Task(queue, entry, token);
            RovegramSaveScheduler.forAccount(queue.account, budget).submit(() -> {
                boolean success = false;
                try {
                    if (!task.stopped())
                        success = runner.run(task);
                } catch (Exception error) {
                    FileLog.e(error);
                }
                final boolean result = success;
                AndroidUtilities.runOnUIThread(() -> {
                    if (accounts.get(queue.account) != queue ||
                        UserConfig.getInstance(queue.account).getClientUserId() != queue.owner)
                        cancel(queue, owned);
                    Runnable stop = owned.stop;
                    owned.stop = null;
                    boolean downloadFailed = owned.policy.state() == RovegramSaveTaskPolicy.State.DOWNLOADING;
                    boolean accepted = owned.policy.finish(token, result);
                    if (accepted && !result && stop != null)
                        stop.run();
                    if (accepted && result)
                        owned.completedAt = System.currentTimeMillis();
                    if (accepted) {
                        if (!result && downloadFailed && task.retryable && owned.retryAttempts < 2)
                            retry(queue, owned);
                        else
                            report(owned, result, !result);
                    }
                    if (owned.policy.state() == RovegramSaveTaskPolicy.State.CANCELLED &&
                        queue.entries.get(key(owned.message)) == owned)
                        queue.entries.remove(key(owned.message));
                    changed(queue);
                    pump(queue);
                });
            });
        }
        changed(queue);
    }

    private static void clearRetry(Entry entry) {
        if (entry.retryWake != null)
            AndroidUtilities.cancelRunOnUIThread(entry.retryWake);
        entry.retryWake = null;
        entry.retryAt = 0;
    }

    private static void retry(Queue queue, Entry entry) {
        long delay = ++entry.retryAttempts == 1 ? 2000 : 4000;
        entry.policy.resume();
        entry.retryAt = SystemClock.elapsedRealtime() + delay;
        entry.retryWake = new Runnable() {
            @Override
            public void run() {
                if (entry.retryWake != this)
                    return;
                entry.retryWake = null;
                if (accounts.get(queue.account) == queue && queue.entries.get(key(entry.message)) == entry &&
                    UserConfig.getInstance(queue.account).getClientUserId() == queue.owner)
                    pump(queue);
                else
                    cancel(queue, entry);
            }
        };
        AndroidUtilities.runOnUIThread(entry.retryWake, delay);
    }

    private static Entry find(int account, MessageObject message) {
        Queue queue = queue(account);
        Entry entry = queue.entries.get(key(message));
        if (entry != null)
            return entry;
        for (Entry candidate : queue.entries.values()) {
            if (candidate.message.getId() == message.getId() &&
                candidate.message.getDialogId() == message.getDialogId())
                entry = candidate;
        }
        return entry;
    }

    public static boolean contains(int account, MessageObject message) {
        Entry entry = find(account, message);
        return entry != null && entry.policy.state() != RovegramSaveTaskPolicy.State.CANCELLED;
    }

    public static boolean isSaved(int account, MessageObject message) {
        Entry entry = find(account, message);
        return entry != null && entry.policy.state() == RovegramSaveTaskPolicy.State.SAVED;
    }

    public static Uri savedUri(int account, MessageObject message) {
        Entry entry = find(account, message);
        return entry == null ? null : entry.output;
    }

    public static boolean hasUnviewed(int account) {
        for (Entry entry : queue(account).entries.values())
            if (entry.policy.state() == RovegramSaveTaskPolicy.State.SAVED && !entry.viewed)
                return true;
        return false;
    }

    public static void markViewed(int account) {
        Queue queue = queue(account);
        boolean changed = false;
        for (Entry entry : queue.entries.values()) {
            if (entry.policy.state() == RovegramSaveTaskPolicy.State.SAVED && !entry.viewed) {
                entry.viewed = true;
                changed = true;
            }
        }
        if (changed)
            changed(queue);
    }

    public static boolean isPaused(int account, MessageObject message) {
        Entry entry = find(account, message);
        return entry != null && entry.policy.state() == RovegramSaveTaskPolicy.State.PAUSED;
    }

    public static boolean isDownloading(int account, MessageObject message) {
        Entry entry = find(account, message);
        return entry != null && entry.policy.state() == RovegramSaveTaskPolicy.State.DOWNLOADING;
    }

    public static boolean hasRunning(int account) {
        Queue queue = queue(account);
        for (Entry entry : queue.entries.values()) {
            RovegramSaveTaskPolicy.State state = entry.policy.state();
            if (state == RovegramSaveTaskPolicy.State.QUEUED || state == RovegramSaveTaskPolicy.State.DOWNLOADING ||
                state == RovegramSaveTaskPolicy.State.SAVING)
                return true;
        }
        return false;
    }

    public static String status(int account, MessageObject message) {
        Entry entry = find(account, message);
        if (entry == null)
            return "";
        int text;
        switch (entry.policy.state()) {
        case QUEUED:
            text = entry.retryAt != 0 ? R.string.RovegramSaveRetrying : R.string.RovegramSaveQueued;
            break;
        case DOWNLOADING:
            text = R.string.RovegramSaveDownloading;
            break;
        case SAVING:
            text = R.string.RovegramSaveWriting;
            break;
        case SAVED:
            text = R.string.RovegramSaveSaved;
            break;
        case FAILED:
            text = R.string.RovegramSaveFailed;
            break;
        default:
            text = entry.runner == null ? R.string.RovegramSaveInterrupted : R.string.RovegramSavePaused;
        }
        return LocaleController.getString(text);
    }

    public static ArrayList<MessageObject> current(int account) {
        return list(queue(account), false);
    }

    public static ArrayList<MessageObject> recent(int account) {
        return list(queue(account), true);
    }

    private static ArrayList<MessageObject> list(Queue queue, boolean saved) {
        ArrayList<MessageObject> result = new ArrayList<>();
        for (Entry entry : queue.entries.values()) {
            RovegramSaveTaskPolicy.State state = entry.policy.state();
            if (state != RovegramSaveTaskPolicy.State.CANCELLED && (state == RovegramSaveTaskPolicy.State.SAVED) == saved)
                result.add(entry.message);
        }
        if (saved) {
            java.util.Collections.reverse(result);
            result.sort(
                    (a,
                     b) -> Long.compare(queue.entries.get(key(b)).completedAt, queue.entries.get(key(a)).completedAt));
        } else {
            result.sort((a, b)
                                -> Boolean.compare(
                                        queue.entries.get(key(a)).policy.state() == RovegramSaveTaskPolicy.State.FAILED,
                                        queue.entries.get(key(b)).policy.state() == RovegramSaveTaskPolicy.State.FAILED));
        }
        ArrayList<MessageObject> display = new ArrayList<>();
        for (MessageObject message : result) {
            Entry entry = queue.entries.get(key(message));
            if (entry.presentation == null)
                entry.presentation = new MessageObject(queue.account, message.messageOwner, false, false);
            entry.presentation.qualityToSave = message.qualityToSave;
            entry.presentation.mediaExists = message.mediaExists;
            entry.presentation.attachPathExists = message.attachPathExists;
            display.add(entry.presentation);
        }
        return display;
    }

    public static void pauseAll(int account) {
        Queue queue = queue(account);
        // Pause the current selection, never future saves or the whole account.
        for (Entry entry : new ArrayList<>(queue.entries.values()))
            pause(entry);
        changed(queue);
    }

    private static void pause(Entry entry) {
        if (!entry.policy.pause())
            return;
        clearRetry(entry);
        if (entry.stop != null)
            entry.stop.run();
    }

    public static void resumeAll(int account) {
        Queue queue = queue(account);
        LinkedHashMap<Uri, ArrayList<MessageObject>> restored = new LinkedHashMap<>();
        for (Entry entry : new ArrayList<>(queue.entries.values())) {
            if (entry.policy.state() != RovegramSaveTaskPolicy.State.PAUSED &&
                entry.policy.state() != RovegramSaveTaskPolicy.State.FAILED)
                continue;
            entry.policy.resume();
            if (entry.runner == null || entry.reported) {
                entry.runner = null;
                entry.completion = null;
                restored.computeIfAbsent(entry.directory, uri -> new ArrayList<>()).add(entry.message);
            }
        }
        for (java.util.Map.Entry<Uri, ArrayList<MessageObject>> group : restored.entrySet())
            MediaController.resumeSaveTasks(queue.account, group.getValue(), group.getKey());
        changed(queue);
        pump(queue);
    }

    private static void resume(Queue queue, Entry entry) {
        entry.policy.resume();
        if (entry.runner == null || entry.reported) {
            entry.runner = null;
            entry.completion = null;
            MediaController.resumeSaveTask(queue.account, entry.message, entry.directory);
        }
    }

    public static void toggle(int account, MessageObject message) {
        Entry entry = find(account, message);
        if (entry == null)
            return;
        Queue queue = queue(account);
        switch (entry.policy.state()) {
        case PAUSED:
        case FAILED:
            resume(queue, entry);
            break;
        default:
            pause(entry);
        }
        changed(queue);
        pump(queue);
    }

    private static void report(Entry entry, boolean saved, boolean failed) {
        clearRetry(entry);
        if (!entry.reported && entry.completion != null) {
            entry.reported = true;
            Completion completion = entry.completion;
            entry.completion = null;
            entry.runner = null;
            completion.complete(saved, failed);
        }
    }

    private static void cancel(Queue queue, Entry entry) {
        clearRetry(entry);
        if (entry.policy.state() != RovegramSaveTaskPolicy.State.SAVED)
            entry.message.putInDownloadsStore = false;
        entry.policy.cancel();
        if (entry.stop != null)
            entry.stop.run();
        report(entry, false, false);
        if (!entry.policy.inFlight() && queue.entries.get(key(entry.message)) == entry)
            queue.entries.remove(key(entry.message));
    }

    public static void cancelAll(int account) {
        Queue queue = queue(account);
        if (queue.cancelling)
            return;
        queue.cancelling = true;
        try {
            for (Entry entry : new ArrayList<>(queue.entries.values())) {
                if (entry.policy.state() != RovegramSaveTaskPolicy.State.SAVED)
                    cancel(queue, entry);
            }
        } finally {
            queue.cancelling = false;
        }
        changed(queue);
        pump(queue);
    }

    static void cancelBatchItem(int account, MessageObject snapshot) {
        Queue queue = queue(account);
        Entry entry = queue.entries.get(key(snapshot));
        // A previous batch may still contain a message reselected in a later batch.
        if (entry != null && entry.message == snapshot && entry.policy.state() != RovegramSaveTaskPolicy.State.SAVED) {
            cancel(queue, entry);
            changed(queue);
        }
    }

    public static void cancel(int account, MessageObject message) {
        Queue queue = queue(account);
        Entry entry = find(account, message);
        if (entry != null && entry.policy.state() != RovegramSaveTaskPolicy.State.SAVED)
            cancel(queue, entry);
        changed(queue);
    }

    public static void startFailed(int account, MessageObject message) {
        Queue queue = queue(account);
        Entry entry = find(account, message);
        if (entry != null) {
            long token = entry.policy.begin();
            if (token != 0)
                entry.policy.finish(token, false);
        }
        changed(queue);
    }

    public static void reorder(int account, MessageObject from, MessageObject to) {
        Queue queue = queue(account);
        ArrayList<Entry> order = new ArrayList<>(queue.entries.values());
        Entry first = find(account, from), second = find(account, to);
        int a = order.indexOf(first), b = order.indexOf(second);
        if (a < 0 || b < 0)
            return;
        java.util.Collections.swap(order, a, b);
        queue.entries.clear();
        for (Entry entry : order)
            queue.entries.put(key(entry.message), entry);
        changed(queue);
    }

    public static void remove(int account, List<MessageObject> messages) {
        Queue queue = queue(account);
        for (MessageObject message : messages) {
            for (Entry entry : new ArrayList<>(queue.entries.values())) {
                if (entry.message.getId() == message.getId() && entry.message.getDialogId() == message.getDialogId()) {
                    cancel(queue, entry);
                    if (!entry.policy.inFlight())
                        queue.entries.remove(key(entry.message));
                }
            }
        }
        changed(queue);
        pump(queue);
    }

    public static void clearRecent(int account) {
        Queue queue = queue(account);
        queue.entries.values().removeIf(entry -> entry.policy.state() == RovegramSaveTaskPolicy.State.SAVED);
        changed(queue);
    }

    private static void changed(Queue queue) {
        ArrayList<MessageObject> recent = list(queue, true);
        for (int i = 100; i < recent.size(); i++)
            queue.entries.remove(key(recent.get(i)));
        if (!queue.persistenceScheduled) {
            queue.persistenceScheduled = true;
            AndroidUtilities.runOnUIThread(() -> {
                queue.persistenceScheduled = false;
                if (accounts.get(queue.account) == queue)
                    persist(queue);
            }, 150);
        }
        NotificationCenter.getInstance(queue.account)
                .postNotificationName(NotificationCenter.onDownloadingFilesChanged);
    }

    private static String encode(org.telegram.tgnet.TLObject object) {
        SerializedData data = new SerializedData();
        object.serializeToStream(data);
        String result = Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP);
        data.cleanup();
        return result;
    }

    private static void persist(Queue queue) {
        if (queue.persistenceBlocked || UserConfig.getInstance(queue.account).getClientUserId() != queue.owner)
            return;
        try {
            JSONObject root = new JSONObject();
            root.put("schema", SCHEMA);
            root.put("owner", queue.owner);
            JSONArray entries = new JSONArray();
            for (Entry entry : queue.entries.values()) {
                if (entry.policy.state() == RovegramSaveTaskPolicy.State.CANCELLED)
                    continue;
                JSONObject value = new JSONObject();
                value.put("message", encode(entry.message.messageOwner));
                if (entry.message.qualityToSave != null)
                    value.put("quality", encode(entry.message.qualityToSave));
                value.put("state", entry.policy.state().name());
                value.put("viewed", entry.viewed);
                value.put("completedAt", entry.completedAt);
                if (entry.directory != null)
                    value.put("directory", entry.directory.toString());
                if (entry.output != null)
                    value.put("output", entry.output.toString());
                entries.put(value);
            }
            for (int i = 0; i < queue.unreadable.length(); i++)
                entries.put(queue.unreadable.get(i));
            root.put("entries", entries);
            MessagesController.getMainSettings(queue.account).edit().putString(PREF, root.toString()).apply();
        } catch (Exception error) {
            FileLog.e(error);
        }
    }

    private static void restore(Queue queue) {
        String json = MessagesController.getMainSettings(queue.account).getString(PREF, null);
        if (json == null || queue.owner == 0)
            return;
        try {
            JSONObject root = new JSONObject(json);
            if (root.optLong("owner") != queue.owner)
                return;
            // A missing schema field defaults to the current format.
            if (root.optLong("schema", SCHEMA) != SCHEMA)
                throw new IllegalArgumentException("Unsupported save checkpoint schema");
            // Each restored entry keeps its own state and destination until resumed.
            JSONArray entries = root.getJSONArray("entries");
            for (int i = 0; i < entries.length(); i++) {
                try {
                    restoreEntry(queue, entries.getJSONObject(i));
                } catch (Exception error) {
                    queue.unreadable.put(entries.get(i));
                    FileLog.e(new IllegalStateException("Unreadable save record retained for recovery"));
                }
            }
        } catch (Exception error) {
            // Keep the most recent whole checkpoint when it cannot be decoded.
            // A new explicit save may replace PREF; it must not erase this recovery copy.
            queue.persistenceBlocked = !MessagesController.getMainSettings(queue.account)
                                                .edit()
                                                .putString(PREF + "_recovery", json)
                                                .commit();
            FileLog.e(new IllegalStateException("Unreadable save checkpoint retained for recovery"));
        }
    }

    private static void restoreEntry(Queue queue, JSONObject value) throws Exception {
        SerializedData data = new SerializedData(Base64.decode(value.getString("message"), Base64.DEFAULT));
        TLRPC.Message message;
        try {
            message = TLRPC.Message.TLdeserialize(data, data.readInt32(true), true);
        } finally {
            data.cleanup();
        }
        if (message == null)
            throw new IllegalArgumentException("Missing saved message");
        Entry entry = new Entry();
        entry.message = new MessageObject(queue.account, message, false, false);
        if (value.has("quality")) {
            data = new SerializedData(Base64.decode(value.getString("quality"), Base64.DEFAULT));
            try {
                entry.message.qualityToSave = TLRPC.Document.TLdeserialize(data, data.readInt32(true), true);
            } finally {
                data.cleanup();
            }
            if (entry.message.qualityToSave == null)
                throw new IllegalArgumentException("Missing saved quality");
        }
        entry.policy = new RovegramSaveTaskPolicy(RovegramSaveTaskPolicy.State.valueOf(value.getString("state")));
        if (value.has("directory"))
            entry.directory = Uri.parse(value.getString("directory"));
        if (value.has("output"))
            entry.output = Uri.parse(value.getString("output"));
        entry.reported = true;
        entry.viewed = value.optBoolean("viewed", true);
        entry.completedAt = value.optLong("completedAt", 0);
        queue.entries.put(key(entry.message), entry);
    }
}
