package org.telegram.messenger;

import java.util.Locale;

/** The language packs bundled with this fork. Other cloud languages retain English fallback. */
public final class RovegramLocalePolicy {
    private RovegramLocalePolicy() {}

    public static String asset(Locale locale) {
        String language = locale == null ? "en" : locale.getLanguage();
        switch (language) {
        case "zh":
            return "localization_zh_cn.bin";
        case "pt":
            return "localization_pt_br.bin";
        case "ar":
        case "de":
        case "es":
        case "it":
        case "ko":
        case "nl":
        case "ru":
        case "uk":
            return "localization_" + language + ".bin";
        default:
            return "localization_en.bin";
        }
    }
}
