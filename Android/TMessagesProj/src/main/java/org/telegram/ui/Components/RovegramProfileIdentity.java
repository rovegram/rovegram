package org.telegram.ui.Components;

import android.graphics.Typeface;
import android.view.View;

import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.RovegramRegistrationEstimate;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Cells.UserInfoCell;

/** Read-only profile metadata. No extra network requests or account-global cache. */
public final class RovegramProfileIdentity {
    private RovegramProfileIdentity() {}

    public static int avatarDc(TLRPC.User user) {
        // A photo's storage DC is not evidence of the account's home DC or location.
        return user != null && user.photo != null && user.photo.dc_id > 0 ? user.photo.dc_id : 0;
    }

    public static int chatAvatarDc(TLRPC.Chat chat) {
        return chat != null && chat.photo != null && chat.photo.dc_id > 0 ? chat.photo.dc_id : 0;
    }

    public static String chatLabel(TLRPC.Chat chat, long fallbackId) {
        int dc = chatAvatarDc(chat);
        return "ID: " + (chat == null ? fallbackId : chat.id) + " · DC: " + (dc == 0 ? "—" : dc);
    }

    public static String chatJson(TLRPC.Chat chat) {
        JSONObject json = new JSONObject();
        try {
            json.put("id", chat.id);
            json.put("type", org.telegram.messenger.ChatObject.isChannel(chat)
                                     ? (chat.megagroup ? "supergroup" : "channel")
                                     : "group");
            json.put("username", chat.username == null ? JSONObject.NULL : chat.username);
            json.put("avatar_dc_id", chatAvatarDc(chat) == 0 ? JSONObject.NULL : chatAvatarDc(chat));
            return json.toString(2);
        } catch (JSONException e) {
            FileLog.e(e);
            return "{}";
        }
    }

    public static ItemOptions showChatMenu(BaseFragment fragment, View anchor, TLRPC.Chat chat) {
        if (chat == null || fragment.getParentActivity() == null)
            return null;
        String id = Long.toString(chat.id);
        int dc = chatAvatarDc(chat);
        String info = dc == 0 ? LocaleController.getString(R.string.RovegramProfileNotProvided)
                              : LocaleController.formatString("RovegramAvatarDataCenterInfo",
                                                              R.string.RovegramAvatarDataCenterInfo, dc);
        ItemOptions menu =
                ItemOptions.makeOptions(fragment, anchor)
                        .setDrawScrim(false)
                        .setDimAlpha(80)
                        .add(R.drawable.msg_copy, LocaleController.getString(R.string.RovegramCopyProfileId),
                             () -> copy(fragment, id))
                        .add(R.drawable.msg_info, LocaleController.getString(R.string.RovegramAvatarDataCenter), info,
                             ()
                                     -> showInfo(fragment, LocaleController.getString(R.string.RovegramAvatarDataCenter),
                                                 info))
                        .add(R.drawable.msg_info, LocaleController.getString(R.string.RovegramProfileJson),
                             () -> showJson(fragment, chatJson(chat)));
        menu.show();
        return menu;
    }

    private static void showJson(BaseFragment fragment, String json) {
        if (fragment.getParentActivity() == null)
            return;
        AlertDialog dialog =
                new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                        .setTitle(LocaleController.getString(R.string.RovegramProfileJson))
                        .setMessage(LocaleController.getString(R.string.RovegramProfileJsonInfo) + "\n\n" + json)
                        .setPositiveButton(LocaleController.getString(R.string.Close), null)
                        .setNeutralButton(LocaleController.getString(R.string.Copy), (d, which) -> copy(fragment, json))
                        .create();
        fragment.showDialog(dialog);
        dialog.getMessageTextView().setTypeface(Typeface.MONOSPACE);
        dialog.getMessageTextView().setTextIsSelectable(true);
    }

    public static String registrationMonth(TLRPC.PeerSettings settings) {
        String value = settings == null ? null : settings.registration_month;
        if (value == null || !value.matches("(?:0?[1-9]|1[0-2])\\.[0-9]{4}")) {
            return null;
        }
        int year = Integer.parseInt(value.substring(value.indexOf('.') + 1));
        return year >= 2013 && year <= 9999 ? value : null;
    }

    public static String label(TLRPC.User user, long fallbackId) {
        int dc = avatarDc(user);
        long id = user == null ? fallbackId : user.id;
        return "ID: " + id + " · DC: " + (dc == 0 ? "—" : dc);
    }

    public static String publicJson(TLRPC.User user, TLRPC.PeerSettings settings) {
        JSONObject json = new JSONObject();
        try {
            // Deliberate allowlist: never serialize raw TL objects or access_hash.
            json.put("id", user == null ? JSONObject.NULL : user.id);
            json.put("username", user == null || UserObject.getPublicUsername(user) == null
                                         ? JSONObject.NULL
                                         : UserObject.getPublicUsername(user));
            json.put("avatar_dc_id", avatarDc(user) == 0 ? JSONObject.NULL : avatarDc(user));
            String month = registrationMonth(settings);
            json.put("registration_month", month == null ? JSONObject.NULL : month);
            long estimate = user == null || month != null ? 0 : RovegramRegistrationEstimate.estimateSeconds(user.id);
            java.text.SimpleDateFormat format = new java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.US);
            format.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            json.put("estimated_registration_month",
                     estimate == 0 ? JSONObject.NULL : format.format(new java.util.Date(estimate * 1000L)));
            return json.toString(2);
        } catch (JSONException e) {
            FileLog.e(e);
            return "{}";
        }
    }

    public static ItemOptions showMenu(BaseFragment fragment, View anchor, TLRPC.User user,
                                       TLRPC.PeerSettings settings) {
        if (user == null || user.id <= 0 || fragment.getParentActivity() == null) {
            return null;
        }
        // Snapshot this peer only: later cache updates cannot redirect a menu action.
        final String id = Long.toString(user.id);
        final int dc = avatarDc(user);
        final String month = registrationMonth(settings);
        final long estimate = month == null ? RovegramRegistrationEstimate.estimateSeconds(user.id) : 0;
        final String registrationTitle = LocaleController.getString(month == null ? R.string.RovegramRegistrationEstimate
                                                                                  : R.string.ContactInfoRegistration);
        final String registrationValue =
                month != null   ? UserInfoCell.displayDate(month)
                : estimate == 0 ? LocaleController.getString(R.string.RovegramRegistrationUnknown)
                                : LocaleController.formatString("RovegramRegistrationEstimateValue",
                                                                R.string.RovegramRegistrationEstimateValue,
                                                                LocaleController.formatYearMont(estimate, true));
        final String unknown = LocaleController.getString(R.string.RovegramProfileNotProvided);
        final String dcInfo = dc == 0 ? unknown
                                      : LocaleController.formatString("RovegramAvatarDataCenterInfo",
                                                                      R.string.RovegramAvatarDataCenterInfo, dc);
        final String json = publicJson(user, settings);
        ItemOptions menu =
                ItemOptions.makeOptions(fragment, anchor)
                        .setDrawScrim(false)
                        .setDimAlpha(80)
                        .add(R.drawable.msg_copy, LocaleController.getString(R.string.RovegramCopyProfileId),
                             () -> copy(fragment, id))
                        .add(R.drawable.msg_info, LocaleController.getString(R.string.RovegramAvatarDataCenter), dcInfo,
                             ()
                                     -> showInfo(fragment, LocaleController.getString(R.string.RovegramAvatarDataCenter),
                                                 dcInfo))
                        .add(R.drawable.msg_calendar, registrationTitle, registrationValue,
                             ()
                                     -> showInfo(
                                             fragment, registrationTitle,
                                             registrationValue +
                                                     (month == null
                                                              ? "\n\n" +
                                                                        LocaleController.getString(
                                                                                R.string.RovegramRegistrationEstimateInfo)
                                                              : "")))
                        .add(R.drawable.msg_info, LocaleController.getString(R.string.RovegramProfileJson), () -> {
                            if (fragment.getParentActivity() == null)
                                return;
                            AlertDialog dialog =
                                    new AlertDialog
                                            .Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                                            .setTitle(LocaleController.getString(R.string.RovegramProfileJson))
                                            .setMessage(LocaleController.getString(R.string.RovegramProfileJsonInfo) +
                                                        "\n\n" + json)
                                            .setPositiveButton(LocaleController.getString(R.string.Close), null)
                                            .setNeutralButton(LocaleController.getString(R.string.Copy),
                                                              (d, which) -> copy(fragment, json))
                                            .create();
                            fragment.showDialog(dialog);
                            dialog.getMessageTextView().setTypeface(Typeface.MONOSPACE);
                            dialog.getMessageTextView().setTextIsSelectable(true);
                        });
        menu.show();
        return menu;
    }

    private static void showInfo(BaseFragment fragment, String title, String message) {
        if (fragment.getParentActivity() != null) {
            fragment.showDialog(new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                                        .setTitle(title)
                                        .setMessage(message)
                                        .setPositiveButton(LocaleController.getString(R.string.OK), null)
                                        .create());
        }
    }

    private static void copy(BaseFragment fragment, String text) {
        AndroidUtilities.addToClipboard(text);
        BulletinFactory.of(fragment).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
    }
}
