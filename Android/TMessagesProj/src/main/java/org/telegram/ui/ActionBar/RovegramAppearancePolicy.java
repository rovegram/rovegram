package org.telegram.ui.ActionBar;

/**
 * Apply defaults only on a fresh installation.
 */
public final class RovegramAppearancePolicy {
    public static final String DAY = (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "Still"), NIGHT = (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "StillNight");

    private RovegramAppearancePolicy() {}

    /** Only map built-in theme keys. Keep imported themes unchanged. */
    public static String replacement(String key) {
        if ((org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "Sand").equals(key))
            return DAY;
        if ((org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "SandNight").equals(key))
            return NIGHT;
        return key;
    }

    public static boolean useDefault(boolean dayChosen, boolean nightChosen, boolean wallpaperChosen,
                                     boolean hasAccount) {
        return !dayChosen && !nightChosen && !wallpaperChosen && !hasAccount;
    }
}
