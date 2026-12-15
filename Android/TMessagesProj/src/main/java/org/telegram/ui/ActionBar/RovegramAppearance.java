package org.telegram.ui.ActionBar;

import java.util.ArrayList;
import java.util.HashMap;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;

/**
 * Native .attheme presets. No replacement wallpaper store or theme
 * preferences.
 */
public final class RovegramAppearance {
    private RovegramAppearance() {}

    /**
     * Filled buttons need dark paint; text-only actions need contrast against
     * the page.
     */
    public static int textButtonColorKey() {
        Theme.ThemeInfo active = Theme.getActiveTheme();
        return active != null && localizedName(active.getKey()) != null ? Theme.key_windowBackgroundWhiteBlueText
                                                                        : Theme.key_featuredStickers_addButton;
    }

    /** Preset opt-in only; custom/global and per-chat providers retain native rendering otherwise. */
    public static int botButtonSurface(Theme.ResourcesProvider provider) {
        Theme.ThemeInfo active = Theme.getActiveTheme();
        if (active == null || !RovegramReadabilityPolicy.isPreset(active.getKey()))
            return 0;
        int surface = Theme.getColor(Theme.key_chat_serviceBackground, provider);
        int text = Theme.getColor(Theme.key_chat_botButtonText, provider);
        return android.graphics.Color.alpha(surface) == 255 && text == 0xffffffff &&
                        RovegramReadabilityPolicy.contrast(text, surface) >= 4.5
                ? surface
                : 0;
    }

    private static final class Preset extends Theme.ThemeInfo {
        private final boolean dark;
        private final int title;

        Preset(String key, String asset, int title, boolean dark, int order, int background, int incoming,
               int outgoing) {
            this.name = key;
            this.assetName = asset;
            this.title = title;
            this.dark = dark;
            this.sortIndex = order;
            setPreviewBackgroundColor(background);
            setPreviewInColor(incoming);
            setPreviewOutColor(outgoing);
            android.util.SparseIntArray colors = Theme.getThemeFileValues(null, asset, new String[1]);
            setPreviewBackgroundColor(colors.get(Theme.key_chat_wallpaper, background));
            setPreviewInColor(colors.get(Theme.key_chat_inBubble, incoming));
            setPreviewOutColor(colors.get(Theme.key_chat_outBubble, outgoing));
        }

        @Override
        public boolean isDark() {
            return dark;
        }

        @Override
        public String getName() {
            return LocaleController.getString(title);
        }
    }

    /**
     * ThemeInfo copies used by per-chat customization retain localized preset
     * names.
     */
    public static String localizedName(String key) {
        if (key == null)
            return null;
        int title;
        switch (key) {
        case (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "Mist"):
            title = R.string.RovegramThemeMist;
            break;
        case (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "Still"):
            title = R.string.RovegramThemeStill;
            break;
        case (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "MistNight"):
            title = R.string.RovegramThemeMistNight;
            break;
        case (org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + "StillNight"):
            title = R.string.RovegramThemeStillNight;
            break;
        default:
            return null;
        }
        return LocaleController.getString(title);
    }

    public static void register(ArrayList<Theme.ThemeInfo> themes, HashMap<String, Theme.ThemeInfo> dictionary) {
        String[] keys = {"Still", "Mist"};
        int[] titles = {R.string.RovegramThemeStill, R.string.RovegramThemeMist};
        int[] nightTitles = {R.string.RovegramThemeStillNight, R.string.RovegramThemeMistNight};
        int[] light = {0xffe8ebf2, 0xffe5ebe7};
        int[] incoming = {0xfffafafc, 0xfffafaf7};
        int[] outgoing = {0xffdce5f4, 0xffd4e4df};
        int[] night = {0xff191f2b, 0xff1a1c1f};
        int[] nightIncoming = {0xff2b303b, 0xff292c30};
        int[] nightOutgoing = {0xff334764, 0xff363a3f};
        for (int i = 0; i < keys.length; i++) {
            for (int n = 0; n < 2; n++) {
                boolean dark = n == 1;
                String key = org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + keys[i] + (dark ? "Night" : "");
                Theme.ThemeInfo preset =
                        new Preset(key, "Rovegram" + keys[i] + (dark ? "Night" : "") + ".attheme", dark ? nightTitles[i] : titles[i], dark, -6 + i * 2 + n,
                                   dark ? night[i] : light[i], dark ? nightIncoming[i] : incoming[i],
                                   dark ? nightOutgoing[i] : outgoing[i]);
                themes.add(preset);
                dictionary.put(key, preset);
            }
        }
    }

    /** Run after imported themes load, before any persisted theme lookup. */
    public static void migrateRetiredPresets(android.content.SharedPreferences main,
                                             android.content.SharedPreferences config,
                                             HashMap<String, Theme.ThemeInfo> dictionary) {
        migrateRetiredKeys(main, new String[] {"theme", "nighttheme"}, dictionary);
        migrateRetiredKeys(config, new String[] {"lastDayTheme", "lastDarkTheme"}, dictionary);
    }

    private static void migrateRetiredKeys(android.content.SharedPreferences prefs, String[] keys,
                                           HashMap<String, Theme.ThemeInfo> dictionary) {
        android.content.SharedPreferences.Editor editor = null;
        for (String key : keys) {
            String old = prefs.getString(key, null);
            String replacement = RovegramAppearancePolicy.replacement(old);
            // A user-imported theme with the same key takes precedence; never rewrite its choice.
            if (old != null && !old.equals(replacement) && !dictionary.containsKey(old)) {
                if (editor == null)
                    editor = prefs.edit();
                editor.putString(key, replacement);
            }
        }
        if (editor != null)
            editor.apply();
    }

    /**
     * Reserve two real font-scaled name lines; keep the native preview drawing
     * unchanged.
     */
    public static int previewRowHeight(android.content.Context context) {
        android.text.TextPaint paint = new android.text.TextPaint();
        paint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 13,
                                                                 context.getResources().getDisplayMetrics()));
        return Math.max(org.telegram.messenger.AndroidUtilities.dp(148),
                        org.telegram.messenger.AndroidUtilities.dp(126) + 2 * paint.getFontMetricsInt(null));
    }

    /**
     * Two day/night pairs inserted into the existing native chat theme
     * selector.
     */
    public static ArrayList<org.telegram.ui.Components.ChatThemeBottomSheet.ChatThemeItem> previewThemes(int account) {
        ArrayList<org.telegram.ui.Components.ChatThemeBottomSheet.ChatThemeItem> result = new ArrayList<>();
        String[] keys = {"Still", "Mist"};
        String[] symbols = {"🌌", "🌫️", "🏖️"};
        for (int i = 0; i < keys.length; i++) {
            EmojiThemes preview = new EmojiThemes(account);
            preview.emoji = symbols[i];
            preview.key = org.telegram.ui.ActionBar.theme.ThemeKey.ofEmoticon(symbols[i]);
            preview.chatTheme = org.telegram.tgnet.TLRPC.ChatTheme.ofEmoticon(symbols[i]);
            for (int index = 0; index < 4; index++) {
                EmojiThemes.ThemeItem item = new EmojiThemes.ThemeItem();
                item.themeInfo = Theme.getTheme(org.telegram.messenger.BuildConfig.ROVEGRAM_THEME_PREFIX + keys[i] + (index >= 2 ? "Night" : ""));
                item.accentId = item.themeInfo.currentAccentId;
                preview.items.add(item);
            }
            preview.loadPreviewColors(account);
            result.add(new org.telegram.ui.Components.ChatThemeBottomSheet.ChatThemeItem(preview));
        }
        return result;
    }

    // Four known assets only. Validate once per process after successful native
    // cache refresh.
    private static final java.util.HashSet<String> checkedAssets = new java.util.HashSet<>();

    public static synchronized boolean assetNeedsRefresh(String assetName, java.io.File cached) {
        if (assetName == null || !assetName.endsWith(".attheme") ||
            localizedName(assetName.substring(0, assetName.length() - 8)) == null ||
            checkedAssets.contains(assetName) || !cached.isFile())
            return false;
        try (java.io.InputStream bundled =
                     org.telegram.messenger.ApplicationLoader.applicationContext.getAssets().open(assetName);
             java.io.InputStream existing = new java.io.FileInputStream(cached)) {
            boolean changed = !java.util.Arrays.equals(assetDigest(bundled), assetDigest(existing));
            if (!changed)
                checkedAssets.add(assetName);
            return changed;
        } catch (Exception error) {
            org.telegram.messenger.FileLog.e(error);
            return true; // Native copy can repair a corrupt preset cache; retry if
                         // that copy fails.
        }
    }

    private static byte[] assetDigest(java.io.InputStream stream) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        int size;
        while ((size = stream.read(buffer)) != -1)
            digest.update(buffer, 0, size);
        return digest.digest();
    }

    /**
     * Use the native sampled image decoder and the selector's existing per-item
     * drawable cache.
     */
    public static android.graphics.drawable.Drawable previewWallpaper(Theme.ThemeInfo info) {
        android.util.SparseIntArray colors = Theme.getThemeFileValues(null, info.assetName, new String[1]);
        int offset = colors.get(Theme.key_wallpaperFileOffset, -1);
        android.graphics.Bitmap bitmap = offset > 0
                                                 ? org.telegram.messenger.AndroidUtilities.getScaledBitmap(
                                                           org.telegram.messenger.AndroidUtilities.dp(112),
                                                           org.telegram.messenger.AndroidUtilities.dp(134), null,
                                                           Theme.getAssetFile(info.assetName).getAbsolutePath(), offset)
                                                 : null;
        if (bitmap == null)
            return new android.graphics.drawable.ColorDrawable(info.getPreviewBackgroundColor());
        android.graphics.drawable.BitmapDrawable drawable = new android.graphics.drawable.BitmapDrawable(
                org.telegram.messenger.ApplicationLoader.applicationContext.getResources(), bitmap);
        drawable.setFilterBitmap(true);
        return drawable;
    }

    /**
     * Existing users, including users of the original default theme, keep their
     * appearance.
     */
    public static boolean isFreshAppearance() {
        android.content.SharedPreferences preferences = MessagesController.getGlobalMainSettings();
        if (!RovegramAppearancePolicy.useDefault(preferences.contains("theme"), preferences.contains("nighttheme"),
                                               preferences.contains("overrideThemeWallpaper") ||
                                                       preferences.contains("selectedBackground2"),
                                               false))
            return false;
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            UserConfig config = UserConfig.getInstance(account);
            // Theme initialization may happen before loadConfig has populated
            // currentUser.
            if (config.isClientActivated() || config.getPreferences().contains("user"))
                return false;
        }
        return true;
    }
}
