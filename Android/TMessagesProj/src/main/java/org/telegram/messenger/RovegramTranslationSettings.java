package org.telegram.messenger;

import android.content.SharedPreferences;

/** Text preferences are account scoped. ML Kit model files themselves are device wide. */
public final class RovegramTranslationSettings {
    private RovegramTranslationSettings() {}

    private static SharedPreferences prefs(int account) {
        return MessagesController.getMainSettings(account);
    }

    public static int mode(int account) {
        return Math.max(0, Math.min(2, prefs(account).getInt((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_engine"), 0)));
    }

    public static void setMode(int account, int mode) {
        prefs(account).edit().putInt((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_engine"), Math.max(0, Math.min(2, mode))).apply();
        MessagesController.getInstance(account).getTranslateController().onTranslationEngineChanged();
    }

    public static boolean fallback(int account) {
        return prefs(account).getBoolean((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_fallback"), true);
    }

    public static void setFallback(int account, boolean enabled) {
        prefs(account).edit().putBoolean((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_fallback"), enabled).apply();
    }

    public static boolean modelConsent(int account) {
        return prefs(account).getBoolean((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_models_approved"), false);
    }

    public static void approveModels(int account) {
        prefs(account).edit().putBoolean((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_models_approved"), true).apply();
    }

    /** Device-wide local worker budget. Zero retains the existing automatic device policy. */
    public static int concurrency() {
        return normalizeConcurrency(
                MessagesController.getGlobalMainSettings().getInt((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_concurrency"), 0));
    }

    public static int normalizeConcurrency(int value) {
        return value >= 2 && value <= 8 && value % 2 == 0 ? value : 0;
    }

    public static int[] concurrencyChoices() {
        return new int[] {0, 2, 4, 6, 8};
    }

    public static void setConcurrency(int value) {
        MessagesController.getGlobalMainSettings()
                .edit()
                .putInt((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_concurrency"), normalizeConcurrency(value))
                .apply();
        RovegramLocalTranslator.onConcurrencyChanged();
    }

    public static int modelLimit() {
        return RovegramTranslationModelPolicy.normalize(MessagesController.getGlobalMainSettings().getInt(
                (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_model_limit"), RovegramTranslationModelPolicy.DEFAULT_LIMIT));
    }

    public static void setModelLimit(int limit) {
        MessagesController.getGlobalMainSettings()
                .edit()
                .putInt((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_translation_model_limit"), RovegramTranslationModelPolicy.normalize(limit))
                .apply();
    }

    public static boolean menuEnabled(int account) {
        SharedPreferences p = prefs(account);
        return p.getBoolean("translate_button",
                            MessagesController.getGlobalMainSettings().getBoolean("translate_button", true));
    }

    public static String actionLabel(int account) {
        return LocaleController.getString(R.string.TranslateMessage);
    }
}
