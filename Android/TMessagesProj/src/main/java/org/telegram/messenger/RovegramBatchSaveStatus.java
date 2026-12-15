package org.telegram.messenger;

import java.util.LinkedHashMap;
import java.util.ArrayList;

/** UI-thread bridge from foreground jobs to Telegram's existing download affordance. */
public final class RovegramBatchSaveStatus {
    private static final class Entry {
        int account, total, done;
        Runnable cancel;
    }

    private static final LinkedHashMap<Integer, Entry> jobs = new LinkedHashMap<>();

    private RovegramBatchSaveStatus() {}

    public static void add(int id, int account, int total, Runnable cancel) {
        if (account < 0)
            return;
        Entry entry = new Entry();
        entry.account = account;
        entry.total = total;
        entry.cancel = cancel;
        jobs.put(id, entry);
        changed(account);
    }

    public static void progress(int id, int done) {
        Entry entry = jobs.get(id);
        if (entry != null && entry.done != done) {
            entry.done = done;
            changed(entry.account);
        }
    }

    public static void remove(int id) {
        Entry entry = jobs.remove(id);
        if (entry != null)
            changed(entry.account);
    }

    public static int total(int account) {
        int n = 0;
        for (Entry entry : jobs.values())
            if (entry.account == account)
                n += entry.total;
        return n;
    }

    public static int done(int account) {
        int n = 0;
        for (Entry entry : jobs.values())
            if (entry.account == account)
                n += entry.done;
        return n;
    }

    public static boolean active(int account) {
        return total(account) > 0;
    }

    public static void cancel(int account) {
        for (Entry entry : new ArrayList<>(jobs.values()))
            if (entry.account == account)
                entry.cancel.run();
    }

    private static void changed(int account) {
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.onDownloadingFilesChanged);
    }
}
