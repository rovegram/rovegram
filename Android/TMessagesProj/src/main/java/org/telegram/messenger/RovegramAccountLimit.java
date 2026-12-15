package org.telegram.messenger;

/** Device-wide admission limit. Never changes slots, credentials or existing sessions. */
public final class RovegramAccountLimit {
    private RovegramAccountLimit() {}

    public static int normalize(int value) {
        return value == 0 || value == 10 || value == 20 ? value : 10;
    }

    public static int get() {
        return normalize(MessagesController.getGlobalMainSettings().getInt((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_account_limit"), 10));
    }

    public static void set(int value) {
        MessagesController.getGlobalMainSettings().edit().putInt((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_account_limit"), normalize(value)).apply();
    }

    public static boolean canAdd() {
        int limit = get();
        return limit == 0 || UserConfig.getActivatedAccountsCount() < limit;
    }
}
