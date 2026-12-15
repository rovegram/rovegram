package org.telegram.ui;

import static org.telegram.messenger.LocaleController.getString;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.ClickableSpan;
import android.view.View;
import java.util.ArrayList;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.RovegramSaveDirectory;
import org.telegram.messenger.RovegramSettings;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.RovegramSettingsValueCell;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

/** Product-only settings; upstream account, privacy and download settings stay in their own pages. */
public class RovegramSoftwareSettingsActivity extends UniversalFragment {
    private static final int DOWNLOADS = 1, SELECTION = 2, RETRIES = 3, INTERVAL = 4, DIRECTORY = 5, TRANSLATION = 7;
    private static final int DOWNLOAD_SPEED = 8, ACCOUNTS = 9, TASKS = 10;
    private final org.telegram.ui.Components.RovegramSettingsScrollState scrollState =
            new org.telegram.ui.Components.RovegramSettingsScrollState("software");
    private final org.telegram.ui.Components.RovegramChoiceMenu choiceMenu =
            new org.telegram.ui.Components.RovegramChoiceMenu();
    private static final int REQUEST_BATCH_DIRECTORY = 7211;
    private final long settingsOwner;
    private final PackageInfo installedPackage = readInstalledPackage();
    private boolean directoryPickerPending;
    private final org.telegram.messenger.RovegramChatJob.Listener taskListener = this::refresh;

    @Override
    public void onResume() {
        super.onResume();
        org.telegram.messenger.RovegramChatJob.listen(taskListener);
        refresh();
        scrollState.apply(this, listView);
    }

    @Override
    public void onPause() {
        scrollState.cancel();
        choiceMenu.dismiss();
        org.telegram.messenger.RovegramChatJob.unlisten(taskListener);
        super.onPause();
    }

    public RovegramSoftwareSettingsActivity(int account) {
        super();
        setCurrentAccount(account);
        settingsOwner = getUserConfig().getClientUserId();
    }

    @Override
    public void saveSelfArgs(android.os.Bundle state) {
        super.saveSelfArgs(state);
        scrollState.save(this, listView, state);
    }

    @Override
    public void restoreSelfArgs(android.os.Bundle state) {
        super.restoreSelfArgs(state);
        scrollState.restore(this, state);
    }

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.RovegramSoftwareSettings);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asButton(TRANSLATION, R.drawable.msg_translate, getString(R.string.RovegramTranslationSettings)));
        int accountLimit = org.telegram.messenger.RovegramAccountLimit.get();
        items.add(RovegramSettingsValueCell.Factory.as(
                ACCOUNTS, R.drawable.msg_contacts, getString(R.string.RovegramAccountLimit),
                accountLimit == 0 ? getString(R.string.RovegramUnlimited) : String.valueOf(accountLimit)));
        org.telegram.messenger.RovegramChatJob task = org.telegram.messenger.RovegramChatJob.get(currentAccount);
        if (task != null && !org.telegram.messenger.RovegramChatJobPolicy.terminal(task.state)) {
            items.add(RovegramSettingsValueCell.Factory.as(TASKS, R.drawable.msg_recent,
                                                         getString(R.string.RovegramChatTasks), task.status()));
        }
        items.add(UItem.asShadow(null));
        items.add(UItem.asHeader(getString(R.string.RovegramBatchSaveTitle)));
        int speed = RovegramSettings.get(currentAccount, RovegramSettings.DOWNLOAD_SPEED);
        items.add(RovegramSettingsValueCell.Factory.as(DOWNLOAD_SPEED, R.drawable.msg_speed,
                                                     getString(R.string.RovegramDownloadSpeed), speedLabel(speed)));
        items.add(RovegramSettingsValueCell.Factory.as(DOWNLOADS, R.drawable.msg_download,
                                                     getString(R.string.RovegramDownloadConcurrency),
                                                     value(RovegramSettings.DOWNLOADS)));
        items.add(RovegramSettingsValueCell.Factory.as(DIRECTORY, R.drawable.msg_folders,
                                                     getString(R.string.RovegramBatchSaveDirectory),
                                                     RovegramSaveDirectory.label(currentAccount)));
        items.add(UItem.asShadow(null));
        items.add(UItem.asHeader(getString(R.string.RovegramForwardSettings)));
        items.add(RovegramSettingsValueCell.Factory.as(SELECTION, R.drawable.msg_select,
                                                     getString(R.string.RovegramSelectionLimit),
                                                     value(RovegramSettings.SELECTION)));
        items.add(RovegramSettingsValueCell.Factory.as(RETRIES, R.drawable.msg_retry,
                                                     getString(R.string.RovegramForwardRetries),
                                                     value(RovegramSettings.RETRIES)));
        items.add(RovegramSettingsValueCell.Factory.as(INTERVAL, R.drawable.msg_autodelete,
                                                     getString(R.string.RovegramForwardInterval),
                                                     value(RovegramSettings.INTERVAL) + " ms"));
        items.add(UItem.asShadow(null));
        if (installedPackage != null)
            items.add(UItem.asCenterShadow(versionFooter()));
    }

    private CharSequence versionFooter() {
        SpannableString text = new SpannableString("Rovegram " + installedPackage.versionName);
        Theme.ResourcesProvider resourcesProvider = getResourceProvider();
        text.setSpan(new ClickableSpan() {
            @Override
            public void onClick(View widget) {
                showVersionInfo();
            }

            @Override
            public void updateDrawState(TextPaint paint) {
                paint.setColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText8, resourcesProvider));
            }
        }, 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }

    private static PackageInfo readInstalledPackage() {
        Context context = ApplicationLoader.applicationContext;
        if (context == null)
            return null;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null || info.versionName.trim().isEmpty() ? null : info;
        } catch (PackageManager.NameNotFoundException e) {
            FileLog.e(e);
            return null;
        }
    }

    private void showVersionInfo() {
        if (getParentActivity() == null || installedPackage == null)
            return;
        long build = Build.VERSION.SDK_INT >= 28 ? installedPackage.getLongVersionCode() : installedPackage.versionCode;
        String info = "Rovegram " + installedPackage.versionName
                + "\nBuild " + build + (BuildVars.DEBUG_VERSION ? " · debug" : " · release")
                + "\nAndroid " + Build.VERSION.RELEASE + " · API " + Build.VERSION.SDK_INT
                + "\nTelegram Android " + BuildVars.TELEGRAM_BASE_VERSION;
        showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle(getString(R.string.RovegramAboutRovegram))
                .setMessage(info)
                .setNegativeButton(getString(R.string.Close), null)
                .setPositiveButton(getString(R.string.RovegramCopyVersion), (dialog, which) -> {
                    if (AndroidUtilities.addToClipboard(info)) {
                        if (Build.VERSION.SDK_INT < 33)
                            toast(R.string.TextCopied);
                    } else {
                        toast(R.string.ErrorOccurred);
                    }
                }).create());
    }

    private String speedLabel(int speed) {
        return getString(speed == 1   ? R.string.RovegramDownloadSpeedFast
                         : speed == 2 ? R.string.RovegramDownloadSpeedExtreme
                                      : R.string.RovegramDownloadSpeedNormal);
    }

    private String value(String key) {
        return String.valueOf(RovegramSettings.get(currentAccount, key));
    }

    private void refresh() {
        if (listView != null)
            listView.adapter.update(true);
    }

    private void choose(View anchor, String key) {
        int[] values = RovegramSettings.choices(key);
        String[] labels = new String[values.length];
        int selected = -1;
        for (int i = 0; i < values.length; i++) {
            labels[i] = String.valueOf(values[i]) + (RovegramSettings.INTERVAL.equals(key) ? "ms" : "");
            if (values[i] == RovegramSettings.get(currentAccount, key))
                selected = i;
        }
        choiceMenu.show(this, anchor, labels, selected, null, which -> {
            RovegramSettings.set(currentAccount, key, values[which]);
            refresh();
        });
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == TRANSLATION)
            presentFragment(new RovegramTranslationSettingsActivity(currentAccount));
        else if (item.id == DOWNLOAD_SPEED)
            showDownloadSpeedMenu(view);
        else if (item.id == DOWNLOADS)
            choose(view, RovegramSettings.DOWNLOADS);
        else if (item.id == SELECTION)
            choose(view, RovegramSettings.SELECTION);
        else if (item.id == RETRIES)
            choose(view, RovegramSettings.RETRIES);
        else if (item.id == INTERVAL)
            choose(view, RovegramSettings.INTERVAL);
        else if (item.id == ACCOUNTS) {
            int[] choices = {10, 20, 0};
            int limit = org.telegram.messenger.RovegramAccountLimit.get();
            choiceMenu.show(this, view, new String[] {"10", "20", getString(R.string.RovegramUnlimited)},
                            limit == 10   ? 0
                            : limit == 20 ? 1
                                          : 2,
                            null, which -> {
                                org.telegram.messenger.RovegramAccountLimit.set(choices[which]);
                                refresh();
                                if (choices[which] == 0)
                                    toast(R.string.RovegramAccountLimitInfo);
                                else
                                    org.telegram.ui.Components.RovegramSettingsFeedback.show(
                                            this, org.telegram.messenger.LocaleController.formatString(
                                                          R.string.RovegramAccountCountHint, choices[which]));
                            });
        } else if (item.id == TASKS)
            org.telegram.ui.Components.RovegramChatTools.showTasks(this);
        else if (item.id == DIRECTORY)
            showDirectoryMenu(view);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    private void showDownloadSpeedMenu(View anchor) {
        choiceMenu.show(this, anchor, new String[] {speedLabel(0), speedLabel(1), speedLabel(2)},
                        RovegramSettings.get(currentAccount, RovegramSettings.DOWNLOAD_SPEED), null, which -> {
                            RovegramSettings.set(currentAccount, RovegramSettings.DOWNLOAD_SPEED, which);
                            refresh();
                            toast(which == 0   ? R.string.RovegramDownloadSpeedNormalInfo
                                  : which == 1 ? R.string.RovegramDownloadSpeedFastInfo
                                               : R.string.RovegramDownloadSpeedExtremeInfo);
                        });
    }

    @Override
    public void onFragmentDestroy() {
        scrollState.cancel();
        directoryPickerPending = false;
        org.telegram.messenger.RovegramChatJob.unlisten(taskListener);
        choiceMenu.dismiss();
        super.onFragmentDestroy();
    }

    @Override
    public void onBecomeFullyHidden() {
        choiceMenu.dismiss();
        super.onBecomeFullyHidden();
    }

    private void showDirectoryMenu(View anchor) {
        choiceMenu.show(this, anchor,
                        new String[] {getString(R.string.RovegramBatchSaveChooseDirectory),
                                      getString(R.string.RovegramBatchSaveDefaultDirectory)},
                        -1, null, which -> {
                            if (which == 1) {
                                RovegramSaveDirectory.set(currentAccount, null);
                                refresh();
                                return;
                            }
                            Intent choose = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                            choose.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
                                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION |
                                            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                            try {
                                directoryPickerPending = true;
                                startActivityForResult(choose, REQUEST_BATCH_DIRECTORY);
                            } catch (Exception e) {
                                directoryPickerPending = false;
                                FileLog.e(e);
                                showDirectoryError();
                            }
                        });
    }

    private void showDirectoryError() {
        toast(R.string.RovegramBatchSaveDirectoryError);
    }

    private void toast(int text) {
        org.telegram.ui.Components.RovegramSettingsFeedback.show(this, text);
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQUEST_BATCH_DIRECTORY)
            return;
        boolean pending = directoryPickerPending;
        directoryPickerPending = false;
        if (!pending || isFinished || getParentActivity() == null ||
            getUserConfig().getClientUserId() != settingsOwner || resultCode != Activity.RESULT_OK || data == null ||
            data.getData() == null)
            return;
        Uri uri = data.getData();
        int permissions =
                data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if ((permissions & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0) {
            showDirectoryError();
            return;
        }
        try {
            getParentActivity().getContentResolver().takePersistableUriPermission(uri, permissions);
            RovegramSaveDirectory.set(currentAccount, uri);
            refresh();
        } catch (Exception e) {
            FileLog.e(e);
            showDirectoryError();
        }
    }
}
