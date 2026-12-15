package org.telegram.messenger;

/**
 * Identity of this build's Android contacts account, not a Telegram login account.
 * The app variant supplies the resource also used by the authenticator and sync adapter.
 * No legacy account migration, enumeration across types, or deletion is performed here.
 */
public final class RovegramAccountIdentity {
    private RovegramAccountIdentity() {}

    public static String accountType() {
        String configured = ApplicationLoader.applicationContext.getString(R.string.rovegram_system_account_type);
        String applicationId = ApplicationLoader.applicationContext.getPackageName();
        boolean legacyTest = applicationId.equals("org.telegram.messenger") ||
                             applicationId.equals("org.telegram.messenger.beta") ||
                             applicationId.equals("org.telegram.messenger.web");
        String expected = legacyTest ? "org.telegram.messenger" : applicationId;
        if (!expected.equals(configured)) {
            throw new IllegalStateException("Contacts identity does not match application ID");
        }
        return configured;
    }

    public static String profileMimeType() {
        return "vnd.android.cursor.item/vnd." + accountType() + ".android.profile";
    }

    public static String voiceCallMimeType() {
        return "vnd.android.cursor.item/vnd." + accountType() + ".android.call";
    }

    public static String videoCallMimeType() {
        return "vnd.android.cursor.item/vnd." + accountType() + ".android.call.video";
    }
}
