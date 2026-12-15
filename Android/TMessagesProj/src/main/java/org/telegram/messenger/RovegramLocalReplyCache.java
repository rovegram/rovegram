package org.telegram.messenger;

import android.os.SystemClock;
import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded weak references for native reply rendering; never owns a message or its media/text. UI thread only. */
public final class RovegramLocalReplyCache {
    private static final int MAX_ENTRIES = 128;
    private static final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, .75f, true);

    private static final class Entry {
        final WeakReference<MessageObject> message;
        final long expires = SystemClock.elapsedRealtime() + RovegramTranslationCache.TTL_MS;

        Entry(MessageObject message) {
            this.message = new WeakReference<>(message);
        }
    }

    private static String key(int account, long owner, long dialog, int message) {
        return account + ":" + owner + ":" + dialog + ":" + message;
    }

    public static void put(int account, long owner, MessageObject message) {
        prune();
        entries.put(key(account, owner, message.getDialogId(), message.getId()), new Entry(message));
        while (entries.size() > MAX_ENTRIES)
            entries.remove(entries.keySet().iterator().next());
    }

    public static MessageObject get(int account, long owner, long dialog, int message) {
        prune();
        Entry entry = entries.get(key(account, owner, dialog, message));
        return entry == null ? null : entry.message.get();
    }

    private static void prune() {
        long now = SystemClock.elapsedRealtime();
        Iterator<Entry> iterator = entries.values().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next();
            if (entry.expires <= now || entry.message.get() == null)
                iterator.remove();
        }
    }

    public static void remove(int account, long owner, long dialog, int message) {
        entries.remove(key(account, owner, dialog, message));
    }

    public static void clearAccount(int account) {
        String prefix = account + ":";
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext())
            if (iterator.next().getKey().startsWith(prefix))
                iterator.remove();
    }

    public static void clear() {
        entries.clear();
    }
}
