package org.telegram.ui.Components;

import static org.telegram.messenger.RovegramChatJobPolicy.MEDIA;
import static org.telegram.messenger.RovegramChatJobPolicy.OTHER;
import static org.telegram.messenger.RovegramChatJobPolicy.POLL;
import static org.telegram.messenger.RovegramChatJobPolicy.REACTIONS;
import static org.telegram.messenger.RovegramChatJobPolicy.State;
import static org.telegram.messenger.RovegramChatJobPolicy.TEXT;
import static org.telegram.messenger.RovegramChatJobPolicy.terminal;
import static org.telegram.messenger.LocaleController.getString;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Calendar;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.RovegramChatJob;
import org.telegram.messenger.RovegramTranslationPolicy;
import org.telegram.messenger.RovegramTranslationSettings;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.TranslateController;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.Premium.LimitReachedBottomSheet;
import org.telegram.ui.FilterCreateActivity;
import org.telegram.ui.RovegramTranslationSettingsActivity;

/** Native menu/sheet adapters. All transport and lifetime state belongs to RovegramChatJob. */
public final class RovegramChatTools {
    public static final int START = 6101, FOLDER = 6102, TRANSLATION = 6103, EXPORT = 6104, DELETE = 6105, TOOLS = 6106;
    private static final int EXPORT_FILE = 7218;
    private final BaseFragment fragment;
    private final int account;
    private final long dialog, owner;
    private final String title;
    private int exportMask = TEXT, exportFrom, exportTo = Integer.MAX_VALUE;
    private String exportFormat = "HTML";
    private boolean pickingFile;
    private final RovegramChoiceMenu choice = new RovegramChoiceMenu();

    public RovegramChatTools(BaseFragment fragment, long dialog, String title) {
        this.fragment = fragment;
        this.account = fragment.getCurrentAccount();
        this.dialog = dialog;
        this.title = title;
        this.owner = UserConfig.getInstance(account).getClientUserId();
    }

    public void destroy() {
        choice.dismiss();
    }

    public static void addChatMenu(ActionBarMenuItem menu, boolean exportable) {
        // Existing mute/search/report/leave and their native permissions remain in place.
        menu.lazilyAddColoredGap();
        menu.lazilyAddSubItem(FOLDER, R.drawable.msg_folders, getString(R.string.FilterAddTo));
        menu.lazilyAddSubItem(TRANSLATION, R.drawable.msg_translate, getString(R.string.RovegramTranslationSettings));
        if (exportable)
            menu.lazilyAddSubItem(EXPORT, R.drawable.msg_download, getString(R.string.RovegramExportChat));
        menu.lazilyAddColoredGap();
        menu.lazilyAddSubItem(DELETE, R.drawable.msg_delete, getString(R.string.RovegramDeleteMine))
                .setColors(Theme.getColor(Theme.key_text_RedRegular), Theme.getColor(Theme.key_text_RedRegular));
    }

    public boolean handle(int id) {
        if (!valid())
            return false;
        if (id == FOLDER)
            folders();
        else if (id == TRANSLATION)
            translation();
        else if (id == EXPORT)
            export();
        else if (id == DELETE)
            deleteMine();
        else if (id == TOOLS)
            tools();
        else
            return false;
        return true;
    }

    private boolean valid() {
        return !fragment.isFinished && fragment.getParentActivity() != null &&
                owner == UserConfig.getInstance(account).getClientUserId();
    }

    private void tools() {
        ArrayList<CharSequence> labels = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();
        labels.add(getString(R.string.RovegramJumpStart));
        actions.add(() -> openChat(START));
        labels.add(getString(R.string.Search));
        actions.add(() -> openChat(-1));
        labels.add(getString(R.string.FilterAddTo));
        actions.add(this::folders);
        labels.add(getString(R.string.RovegramTranslationSettings));
        actions.add(this::translation);
        if (RovegramChatJob.canExport(account, dialog)) {
            labels.add(getString(R.string.RovegramExportChat));
            actions.add(this::export);
        }
        labels.add(getString(R.string.RovegramDeleteMine));
        actions.add(this::deleteMine);
        fragment.showDialog(
                new BottomSheet.Builder(fragment.getParentActivity(), false, fragment.getResourceProvider())
                        .setTitle(getString(R.string.RovegramChatTools))
                        .setItems(labels.toArray(new CharSequence[0]), (d, which) -> actions.get(which).run())
                        .create());
    }

    private void openChat(int action) {
        Bundle args = new Bundle();
        args.putLong(dialog > 0 ? "user_id" : "chat_id", Math.abs(dialog));
        args.putInt((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_open_tool"), action);
        ChatActivity chat = new ChatActivity(args);
        chat.setCurrentAccount(account);
        fragment.presentFragment(chat);
    }

    private void folders() {
        if (!valid())
            return;
        ArrayList<MessagesController.DialogFilter> filters = new ArrayList<>();
        ArrayList<CharSequence> labels = new ArrayList<>();
        MessagesController mc = MessagesController.getInstance(account);
        for (MessagesController.DialogFilter f : mc.getDialogFilters()) {
            if (f.isDefault())
                continue;
            filters.add(f);
            labels.add((f.alwaysShow.contains(dialog) ? "✓  " : "") + f.name);
        }
        labels.add(getString(R.string.FilterNew));
        showChoices(fragment, getString(R.string.FilterAddTo), labels.toArray(new CharSequence[0]), which -> {
            if (!valid())
                return;
            ArrayList<Long> selected = new ArrayList<>();
            selected.add(dialog);
            if (which == filters.size()) {
                fragment.presentFragment(new FilterCreateActivity(null, selected));
                return;
            }
            MessagesController.DialogFilter f = filters.get(which);
            if (!mc.getDialogFilters().contains(f))
                return;
            if (f.alwaysShow.contains(dialog)) {
                toast(R.string.RovegramAlreadyInFolder);
                return;
            }
            int limit = UserConfig.getInstance(account).isPremium() ? mc.config.dialogFiltersChatsLimitPremium.get()
                                                                    : mc.config.dialogFiltersChatsLimitDefault.get();
            if (f.alwaysShow.size() >= limit) {
                fragment.showDialog(new LimitReachedBottomSheet(fragment, fragment.getParentActivity(),
                                                                LimitReachedBottomSheet.TYPE_CHATS_IN_FOLDER, account,
                                                                fragment.getResourceProvider()));
                return;
            }
            ArrayList<Long> include = new ArrayList<>(f.alwaysShow), exclude = new ArrayList<>(f.neverShow);
            include.add(dialog);
            exclude.remove(dialog);
            // Official save code updates the same local/controller/cloud filter, retaining local pin integration.
            FilterCreateActivity.saveFilterToServer(f, f.flags, f.name, f.entities, f.title_noanimate, f.color, include,
                                                    exclude, f.pinnedDialogs.clone(), false, false, true, true, true,
                                                    fragment, () -> toast(R.string.Done));
        });
    }

    private void translation() {
        if (!valid())
            return;
        TranslateController controller = MessagesController.getInstance(account).getTranslateController();
        Sheet s = new Sheet(fragment, getString(R.string.RovegramTranslationSettings));
        TextSettingsCell target = s.row(getString(R.string.TranslateTo),
                                        TranslateAlert2.languageName(controller.getDialogTranslateTo(dialog)));
        target.setOnClickListener(v -> {
            ArrayList<TranslateController.Language> languages = TranslateController.getLanguages();
            ArrayList<CharSequence> names = new ArrayList<>();
            ArrayList<String> tags = new ArrayList<>();
            for (TranslateController.Language language : languages) {
                if (controller.useLocalChatTranslation() &&
                    com.google.mlkit.nl.translate.TranslateLanguage.fromLanguageTag(
                            RovegramTranslationPolicy.languageTag(language.code)) == null)
                    continue;
                names.add(language.displayName);
                tags.add(language.code);
            }
            Sheet languagesSheet =
                    choices(fragment, getString(R.string.TranslateTo), names.toArray(new CharSequence[0]), which -> {
                        if (!valid())
                            return;
                        controller.setDialogTranslateTo(dialog, tags.get(which));
                        target.setTextAndValue(getString(R.string.TranslateTo), names.get(which), true);
                    });
            languagesSheet.prepare();
            s.showChild(languagesSheet.sheet);
        });
        TextCheckCell all = s.check(getString(R.string.RovegramTranslateAll), controller.isTranslatingDialog(dialog));
        all.setEnabled(controller.isFeatureAvailable(dialog) && dialog != owner);
        all.setAlpha(all.isEnabled() ? 1f : .5f);
        all.setOnClickListener(v -> {
            boolean enable = !controller.isTranslatingDialog(dialog);
            s.sheet.dismiss();
            RovegramChatTranslationUI.toggle(fragment, dialog, enable);
        });
        s.row(getString(R.string.RovegramTranslationEngine), getString(R.string.Settings)).setOnClickListener(v -> {
            s.sheet.dismiss();
            fragment.presentFragment(new RovegramTranslationSettingsActivity(account));
        });
        s.show();
    }

    private void export() {
        if (!valid() || !RovegramChatJob.canExport(account, dialog))
            return;
        if (hasPending())
            return;
        Sheet s = new Sheet(fragment, getString(R.string.RovegramExportChat));
        s.info(getString(R.string.RovegramExportInfo));
        TextSettingsCell format = s.row(getString(R.string.RovegramExportFormat), exportFormat);
        format.setOnClickListener(v
                                  -> choice.show(fragment, v, new String[] {"HTML", "TXT"},
                                                 "HTML".equals(exportFormat) ? 0 : 1, null, which -> {
                                                     exportFormat = which == 0 ? "HTML" : "TXT";
                                                     format.setTextAndValue(getString(R.string.RovegramExportFormat),
                                                                            exportFormat, true);
                                                 }));
        TextSettingsCell data =
                s.row(getString(R.string.RovegramExportData),
                      getString(exportMask == TEXT ? R.string.RovegramTextMessages : R.string.RovegramExportDescriptions));
        data.setOnClickListener(v
                                -> choice.show(fragment, v,
                                               new String[] {getString(R.string.RovegramTextMessages),
                                                             getString(R.string.RovegramExportDescriptions)},
                                               exportMask == TEXT ? 0 : 1, null, which -> {
                                                   exportMask = which == 0 ? TEXT : TEXT | MEDIA | POLL | OTHER;
                                                   data.setTextAndValue(
                                                           getString(R.string.RovegramExportData),
                                                           getString(which == 0 ? R.string.RovegramTextMessages
                                                                                : R.string.RovegramExportDescriptions),
                                                           true);
                                               }));
        TextSettingsCell from = s.row(getString(R.string.RovegramFrom), date(exportFrom, true));
        from.setOnClickListener(v -> pickDate(s, exportFrom, false, value -> {
                                    exportFrom = value;
                                    from.setTextAndValue(getString(R.string.RovegramFrom), date(value, true), true);
                                }));
        TextSettingsCell to = s.row(getString(R.string.RovegramUntil), date(exportTo, false));
        to.setOnClickListener(v -> pickDate(s, exportTo, true, value -> {
                                  exportTo = value;
                                  to.setTextAndValue(getString(R.string.RovegramUntil), date(value, false), true);
                              }));
        s.button(getString(R.string.RovegramChooseExportFile), false, () -> {
            if (!valid() || pickingFile)
                return;
            if (exportFrom > exportTo) {
                toast(R.string.RovegramInvalidDates);
                return;
            }
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                                    .addCategory(Intent.CATEGORY_OPENABLE)
                                    .setType("HTML".equals(exportFormat) ? "text/html" : "text/plain")
                                    .putExtra(Intent.EXTRA_TITLE,
                                              "chat-" + Math.abs(dialog) + "-" + System.currentTimeMillis() +
                                                      ("HTML".equals(exportFormat) ? ".html" : ".txt"));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            try {
                fragment.startActivityForResult(intent, EXPORT_FILE);
                pickingFile = true;
                s.sheet.dismiss();
            } catch (Exception e) {
                FileLog.e(e);
                toast(R.string.RovegramJobStorageError);
            }
        });
        s.show();
    }

    public boolean onActivityResult(int requestCode, int resultCode, Intent intent) {
        if (requestCode != EXPORT_FILE)
            return false;
        boolean pending = pickingFile;
        pickingFile = false;
        if (!pending || !valid() || resultCode != Activity.RESULT_OK || intent == null || intent.getData() == null)
            return true;
        Uri uri = intent.getData();
        try {
            fragment.getParentActivity().getContentResolver().takePersistableUriPermission(
                    uri, intent.getFlags() &
                                 (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        } catch (Exception ignored) { /* Provider may grant only a process-scoped URI. Retry will report access failure.
                                       */
        }
        RovegramChatJob job = RovegramChatJob.create(account, dialog, title, true, exportMask, exportFrom,
                                                 Math.min(exportTo, (int)(System.currentTimeMillis() / 1000)),
                                                 exportFormat, uri.toString());
        if (job != null)
            showTasks(fragment);
        else
            toast(R.string.RovegramJobBusy);
        return true;
    }

    private boolean hasPending() {
        RovegramChatJob job = RovegramChatJob.get(account);
        if (job != null && !terminal(job.state)) {
            showTasks(fragment);
            return true;
        }
        return false;
    }

    private void deleteMine() {
        if (!valid() || hasPending())
            return;
        final int[] mask = {TEXT | MEDIA | POLL | OTHER};
        final int[] range = {0, Integer.MAX_VALUE};
        Sheet s = new Sheet(fragment, getString(R.string.RovegramDeleteMine));
        s.info(getString(R.string.RovegramDeleteMineInfo));
        TextSettingsCell from = s.row(getString(R.string.RovegramFrom), date(0, true));
        from.setOnClickListener(v -> pickDate(s, range[0], false, value -> {
                                    range[0] = value;
                                    from.setTextAndValue(getString(R.string.RovegramFrom), date(value, true), true);
                                }));
        TextSettingsCell to = s.row(getString(R.string.RovegramUntil), date(Integer.MAX_VALUE, false));
        to.setOnClickListener(v -> pickDate(s, range[1], true, value -> {
                                  range[1] = value;
                                  to.setTextAndValue(getString(R.string.RovegramUntil), date(value, false), true);
                              }));
        int[] flags = {TEXT, MEDIA, POLL, REACTIONS, OTHER};
        int[] names = {R.string.RovegramTextMessages, R.string.RovegramMediaFiles, R.string.RovegramPollMessages,
                       R.string.RovegramMyReactions, R.string.RovegramOtherMessages};
        for (int i = 0; i < flags.length; i++) {
            final int bit = flags[i];
            TextCheckCell cell = s.check(getString(names[i]), (mask[0] & bit) != 0);
            cell.setOnClickListener(v -> {
                mask[0] ^= bit;
                cell.setChecked((mask[0] & bit) != 0);
            });
        }
        s.button(getString(R.string.Delete), true, () -> {
            if (mask[0] == 0) {
                toast(R.string.RovegramChooseType);
                return;
            }
            if (range[0] > range[1]) {
                toast(R.string.RovegramInvalidDates);
                return;
            }
            s.showChild(
                    new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                            .setTitle(getString(R.string.RovegramDeleteMineConfirm))
                            .setMessage(getString(R.string.RovegramDeleteMineInfo))
                            .setNegativeButton(getString(R.string.Cancel), null)
                            .setPositiveButton(getString(R.string.Delete),
                                               (d, which) -> {
                                                   if (!valid())
                                                       return;
                                                   RovegramChatJob job = RovegramChatJob.create(
                                                           account, dialog, title, false, mask[0], range[0],
                                                           Math.min(range[1], (int)(System.currentTimeMillis() / 1000)),
                                                           "", "");
                                                   s.sheet.dismiss();
                                                   if (job != null)
                                                       showTasks(fragment);
                                                   else
                                                       toast(R.string.RovegramJobBusy);
                                               })
                            .create());
        });
        s.show();
    }

    private String date(int value, boolean start) {
        return value == 0            ? getString(R.string.RovegramEarliest)
        : value == Integer.MAX_VALUE ? getString(R.string.RovegramNow)
                                     : LocaleController.formatDateChat(value);
    }

    private void pickDate(Sheet s, int value, boolean end, java.util.function.IntConsumer result) {
        if (!valid())
            return;
        Calendar cal = Calendar.getInstance();
        if (value != 0 && value != Integer.MAX_VALUE)
            cal.setTimeInMillis(value * 1000L);
        DatePickerDialog picker = new DatePickerDialog(fragment.getParentActivity(), (view, year, month, day) -> {
            Calendar selected = Calendar.getInstance();
            selected.set(year, month, day, end ? 23 : 0, end ? 59 : 0, end ? 59 : 0);
            selected.set(Calendar.MILLISECOND, 0);
            result.accept((int)Math.min(Integer.MAX_VALUE, selected.getTimeInMillis() / 1000));
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH));
        picker.getDatePicker().setMaxDate(System.currentTimeMillis());
        picker.setButton(DatePickerDialog.BUTTON_NEUTRAL, getString(end ? R.string.RovegramNow : R.string.RovegramEarliest),
                         (d, w) -> result.accept(end ? Integer.MAX_VALUE : 0));
        s.showChild(picker);
    }

    private void toast(int key) {
        android.widget.Toast
                .makeText(ApplicationLoader.applicationContext, getString(key), android.widget.Toast.LENGTH_LONG)
                .show();
    }

    public static void showTasks(BaseFragment fragment) {
        RovegramChatJob job = RovegramChatJob.get(fragment.getCurrentAccount());
        Sheet s = new Sheet(fragment, getString(R.string.RovegramChatTasks));
        if (job == null) {
            s.info(getString(R.string.RovegramNoChatTasks));
            s.show();
            return;
        }
        s.info(job.title);
        TextView progress = s.info(job.status());
        TextView detail = s.info(statusHint(job));
        TextView action = s.button(getString(R.string.Retry), false, () -> {
            if (job.state == State.PAUSED)
                job.resume();
        });
        TextView cancel = s.button(getString(R.string.Cancel), true, job::cancel);
        TextView back = s.button(getString(R.string.RovegramReturnToApp), false, () -> s.sheet.dismiss());
        if (!androidx.core.app.NotificationManagerCompat.from(ApplicationLoader.applicationContext)
                     .areNotificationsEnabled()) {
            s.button(getString(R.string.RovegramOpenTaskNotifications), false, () -> {
                Intent intent = android.os.Build.VERSION.SDK_INT >= 26
                                        ? new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                                  .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,
                                                            ApplicationLoader.applicationContext.getPackageName())
                                        : new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                     Uri.parse("package:" +
                                                               ApplicationLoader.applicationContext.getPackageName()));
                try {
                    fragment.getParentActivity().startActivity(intent);
                } catch (Exception e) {
                    FileLog.e(e);
                }
            });
        }
        RovegramChatJob.Listener listener = () -> {
            progress.setText(job.status());
            detail.setText(statusHint(job));
            action.setVisibility(job.state == State.PAUSED ? View.VISIBLE : View.GONE);
            cancel.setVisibility(terminal(job.state) ? View.GONE : View.VISIBLE);
            back.setText(getString(terminal(job.state) ? R.string.Done : R.string.RovegramReturnToApp));
        };
        listener.changed();
        RovegramChatJob.listen(listener);
        s.onDismiss = () -> RovegramChatJob.unlisten(listener);
        s.show();
    }

    public static void showChoices(BaseFragment fragment, String title, CharSequence[] labels,
                                   java.util.function.IntConsumer callback) {
        choices(fragment, title, labels, callback).show();
    }

    private static String statusHint(RovegramChatJob job) {
        if (!job.error.isEmpty())
            return job.error;
        return getString(androidx.core.app.NotificationManagerCompat.from(ApplicationLoader.applicationContext)
                                         .areNotificationsEnabled()
                                 ? R.string.RovegramJobBackgroundInfo
                                 : R.string.RovegramTaskNotificationsOff);
    }

    private static Sheet choices(BaseFragment fragment, String title, CharSequence[] labels,
                                 java.util.function.IntConsumer callback) {
        Sheet sheet = new Sheet(fragment, title);
        for (int i = 0; i < labels.length; i++) {
            final int position = i;
            sheet.row(labels[i].toString(), null).setOnClickListener(v -> {
                sheet.sheet.dismiss();
                callback.accept(position);
            });
        }
        return sheet;
    }

    private static final class Sheet {
        final BaseFragment fragment;
        final LinearLayout root, body;
        final BottomSheet sheet;
        private final ScrollView scroll;
        int rows;
        android.app.Dialog child;
        Runnable onDismiss;

        Sheet(BaseFragment fragment, String title) {
            this.fragment = fragment;
            Context context = fragment.getParentActivity();
            root = new LinearLayout(context);
            root.setOrientation(LinearLayout.VERTICAL);
            body = new LinearLayout(context);
            body.setOrientation(LinearLayout.VERTICAL);
            scroll = new ScrollView(context);
            scroll.setFillViewport(false);
            scroll.addView(body);
            root.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
            sheet = new BottomSheet.Builder(context, false, fragment.getResourceProvider())
                            .setTitle(title)
                            .setCustomView(root)
                            .create();
        }

        TextView info(String text) {
            TextView view = new TextView(root.getContext());
            view.setTextSize(14);
            view.setText(text);
            view.setTextColor(Theme.getColor(Theme.key_dialogTextGray, fragment.getResourceProvider()));
            view.setPadding(AndroidUtilities.dp(22), AndroidUtilities.dp(10), AndroidUtilities.dp(22),
                            AndroidUtilities.dp(10));
            body.addView(view, new LinearLayout.LayoutParams(-1, -2));
            rows++;
            return view;
        }

        TextSettingsCell row(String name, CharSequence value) {
            TextSettingsCell cell = new TextSettingsCell(root.getContext(), fragment.getResourceProvider());
            cell.setTextAndValue(name, value, true);
            cell.setBackground(Theme.getSelectorDrawable(false));
            body.addView(cell, new LinearLayout.LayoutParams(-1, -2));
            rows++;
            return cell;
        }

        TextCheckCell check(String name, boolean enabled) {
            TextCheckCell cell = new TextCheckCell(root.getContext(), 21, false, fragment.getResourceProvider());
            cell.setTextAndCheck(name, enabled, true);
            cell.setBackground(Theme.getSelectorDrawable(false));
            body.addView(cell, new LinearLayout.LayoutParams(-1, -2));
            rows++;
            return cell;
        }

        TextView button(String name, boolean destructive, Runnable run) {
            TextView button = new TextView(root.getContext());
            button.setText(name);
            button.setTextSize(16);
            button.setGravity(Gravity.CENTER);
            button.setTypeface(AndroidUtilities.bold());
            int color = Theme.getColor(destructive ? Theme.key_text_RedBold : Theme.key_dialogTextBlue,
                                       fragment.getResourceProvider());
            button.setTextColor(color);
            button.setBackground(Theme.getSelectorDrawable(color & 0x22ffffff, false));
            button.setMinHeight(AndroidUtilities.dp(50));
            button.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16),
                              AndroidUtilities.dp(12));
            button.setOnClickListener(v -> run.run());
            root.addView(button, new LinearLayout.LayoutParams(-1, -2));
            return button;
        }

        void prepare() {
            // Scroll options; primary/exit controls stay outside the scrollable body.
            int max = (int)(AndroidUtilities.displaySize.y * .5f);
            body.measure(View.MeasureSpec.makeMeasureSpec(
                                 Math.max(1, AndroidUtilities.displaySize.x - AndroidUtilities.dp(32)),
                                 View.MeasureSpec.AT_MOST),
                         View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            if (body.getMeasuredHeight() > max)
                scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, max));
        }

        void showChild(android.app.Dialog dialog) {
            if (child != null)
                child.dismiss();
            child = dialog;
            child.setCanceledOnTouchOutside(true);
            child.show();
        }

        void show() {
            prepare();
            fragment.showDialog(sheet, d -> {
                if (child != null) {
                    child.dismiss();
                    child = null;
                }
                if (onDismiss != null)
                    onDismiss.run();
            });
        }
    }
}
