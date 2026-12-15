package org.telegram.messenger;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.function.LongSupplier;

/** Process-only LRU. No files, message database, or account-independent text keys. */
public final class RovegramTranslationCache {
    public static final int MAX_ENTRIES = 256;
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    public static final long TTL_MS = 15 * 60_000L;
    private final LongSupplier clock;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private int bytes;

    private static final class Entry {
        final String text;
        final long expires;
        final int bytes;

        Entry(String key, String text, long expires) {
            this.text = text;
            this.expires = expires;
            bytes = 512 + 2 * (key.length() + text.length());
        }
    }

    public RovegramTranslationCache(LongSupplier clock) {
        this.clock = clock;
    }

    public static String key(int account, long owner, String source, String target, String text) {
        return account + ":" + owner + ":" + source + ":" + target + ":" + text;
    }

    public String get(String key) {
        prune();
        Entry entry = entries.get(key);
        return entry == null ? null : entry.text;
    }

    public void put(String key, String text) {
        prune();
        Entry old = entries.remove(key);
        if (old != null)
            bytes -= old.bytes;
        Entry entry = new Entry(key, text, clock.getAsLong() + TTL_MS);
        if (entry.bytes > MAX_BYTES)
            return;
        entries.put(key, entry);
        bytes += entry.bytes;
        Iterator<Entry> iterator = entries.values().iterator();
        while (entries.size() > MAX_ENTRIES || bytes > MAX_BYTES) {
            bytes -= iterator.next().bytes;
            iterator.remove();
        }
    }

    public void prune() {
        long now = clock.getAsLong();
        Iterator<Entry> iterator = entries.values().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next();
            if (now >= entry.expires) {
                bytes -= entry.bytes;
                iterator.remove();
            }
        }
    }

    public void clear() {
        entries.clear();
        bytes = 0;
    }

    public void clearAccount(int account) {
        String prefix = account + ":";
        Iterator<java.util.Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            java.util.Map.Entry<String, Entry> entry = iterator.next();
            if (entry.getKey().startsWith(prefix)) {
                bytes -= entry.getValue().bytes;
                iterator.remove();
            }
        }
    }

    public int bytes() {
        prune();
        return bytes;
    }

    public int size() {
        prune();
        return entries.size();
    }
}
