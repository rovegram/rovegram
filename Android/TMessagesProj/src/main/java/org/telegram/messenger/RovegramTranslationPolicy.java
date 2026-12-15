package org.telegram.messenger;

/** Pure routing rules, deliberately independent of Android and Telegram RPC types. */
public final class RovegramTranslationPolicy {
    public static final int AUTO = 0, LOCAL_ONLY = 1, OFFICIAL_ONLY = 2;

    private RovegramTranslationPolicy() {}

    public static boolean useLocalForMessage(int mode) {
        return mode == LOCAL_ONLY;
    }

    public static boolean useLocalForChat(int mode, boolean premium) {
        return mode == LOCAL_ONLY || mode == AUTO && !premium;
    }

    public static boolean canFallback(int mode, boolean enabled) {
        return mode == AUTO && enabled;
    }

    /** Emoji, punctuation and numbers alone carry no language for a detector or translation model. */
    public static boolean hasLanguageText(String text) {
        if (text == null)
            return false;
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            if (Character.isLetter(codePoint))
                return true;
            offset += Character.charCount(codePoint);
        }
        return false;
    }

    public static String languageTag(String tag) {
        if (tag == null)
            return null;
        String language = tag.toLowerCase(java.util.Locale.ROOT).replace('_', '-').split("-")[0];
        if ("nb".equals(language))
            return "no";
        if ("fil".equals(language))
            return "tl";
        if ("iw".equals(language))
            return "he";
        return language;
    }
}
