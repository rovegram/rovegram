package org.telegram.messenger;

import android.content.SharedPreferences;

/** Account-local product preferences. Keep upstream protocol limits outside this class. */
public final class RovegramSettings {
    public static final String DOWNLOADS = (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_batch_downloads");
    public static final String SELECTION = (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_selection_limit");
    public static final String RETRIES = (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_forward_retries");
    public static final String INTERVAL = (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_forward_interval");
    public static final String DOWNLOAD_SPEED = (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_download_speed");

    private RovegramSettings() {}

    private static SharedPreferences prefs(int account) {
        return MessagesController.getMainSettings(account);
    }

    public static int bounded(String key, int value) {
        int nearest = choices(key)[0];
        for (int choice : choices(key)) {
            // Normalize historical choices without overflow; ties prefer the higher choice.
            if (Math.abs((long)value - choice) <= Math.abs((long)value - nearest))
                nearest = choice;
        }
        return nearest;
    }

    public static int[] choices(String key) {
        if (DOWNLOAD_SPEED.equals(key))
            return new int[] {0, 1, 2};
        if (DOWNLOADS.equals(key))
            return new int[] {1, 3, 5, 7, 9};
        if (SELECTION.equals(key))
            return new int[] {100, 200, 300};
        if (RETRIES.equals(key))
            return new int[] {1, 3, 5, 7};
        if (INTERVAL.equals(key))
            return new int[] {400, 800, 1500, 3000, 5000};
        throw new IllegalArgumentException("Unknown software setting: " + key);
    }

    public static int get(int account, String key) {
        int fallback = DOWNLOAD_SPEED.equals(key) ? 0
                       : DOWNLOADS.equals(key)    ? 3
                       : SELECTION.equals(key)    ? 100
                       : RETRIES.equals(key)      ? 3
                                                  : 400;
        return bounded(key, prefs(account).getInt(key, fallback));
    }

    public static void set(int account, String key, int value) {
        prefs(account).edit().putInt(key, bounded(key, value)).apply();
        if (DOWNLOADS.equals(key)) {
            RovegramSaveScheduler.update(account, get(account, key));
            RovegramSaveTasks.start(account);
        }
    }
}
