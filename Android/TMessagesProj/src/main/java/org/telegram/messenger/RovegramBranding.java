package org.telegram.messenger;

/** Product identity only; official services, attribution, links and message contents stay intact. */
public final class RovegramBranding {
    private RovegramBranding() {}

    public static boolean isApplicationName(String key) {
        return "AppName".equals(key) || "AppNameBeta".equals(key) || "RovegramAppName".equals(key) ||
                "NotificationHiddenName".equals(key) || "NotificationHiddenChatName".equals(key) ||
                "SecretChatName".equals(key);
    }

    /** Apply before the intro parses its existing bold/HTML markers; never apply to arbitrary text. */
    public static String introText(String text) {
        return text.replace("Telegram", "Rovegram")
                .replace("TELEGRAM", "Rovegram")
                .replace("تيليجرام", "Rovegram")
                .replace("تيليغرام", "Rovegram")
                .replace("تلگرام", "Rovegram")
                .replace("텔레그램", "Rovegram");
    }

    /** Explicit local-app copy only; never rewrite official service or account descriptions globally. */
    public static String uiText(String key, String text) {
        if (key == null || text == null)
            return text;
        switch (key) {
        case "NoChats":
        case "NotificationsPermissionAlertSubtitle":
        case "ImportImportingInfo":
        case "CreateNewThemeAlert":
        case "ProfilePopupNotificationInfo":
        case "LanguageUnknownCustomAlert":
        case "UseProxySponsorInfo":
        case "LowDiskSpaceMessage":
        case "ClearingCacheDescription":
        case "AppLocked":
        case "UnlockToUse":
        case "OpenInTelegramBrowser":
        case "BrowserSettingsCustomTabs":
        case "BrowserSettingsNoCustomTabsInfo":
        case "BrowserSettingsEnableInfo":
        case "BrowserSettingsCookiesInfo":
        case "BrowserExternalRestricted":
        case "AgeVerificationNeedCameraPermission":
        case "UnsupportedBlockMessage":
        case "UnsupportedMessageMessage":
        case "Gift2ExportTONUpdateRequiredText":
        case "RoundVideoCompositionInfo":
            return introText(text);
        default:
            return text;
        }
    }
}
