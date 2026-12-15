package org.telegram.ui.Components;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.RovegramModelDownloadProgress;
import org.telegram.messenger.RovegramTranslationModelCatalog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

/** Native scrollable dialog; the settings page owns inventory and SDK operation lifecycles. */
public final class RovegramTranslationModelsDialog {
    private final BaseFragment owner;
    private final int account;
    private final long user;
    private final Consumer<String> download, delete;
    private final Runnable retry;
    private final ArrayList<String> supported;
    private final HashMap<String, ModelAction> buttons = new HashMap<>();
    private final HashMap<String, LinearLayout> rows = new HashMap<>();
    private final Set<String> installed = new HashSet<>();
    private AlertDialog dialog, confirmation;
    private LinearLayout content, list;
    private TextView status, retryButton;
    private boolean blocked, loading, failed, busy;
    private String activeTag;
    private int visibleRows;
    private final java.util.Map<String, RovegramModelDownloadProgress.Snapshot> progress = new HashMap<>();
    private ScrollView scroller;

    public RovegramTranslationModelsDialog(BaseFragment owner, ArrayList<String> supported, Consumer<String> download,
                                         Consumer<String> delete, Runnable retry) {
        this.owner = owner;
        account = owner.getCurrentAccount();
        user = UserConfig.getInstance(account).getClientUserId();
        this.supported = supported;
        this.download = download;
        this.delete = delete;
        this.retry = retry;
    }

    private boolean valid() {
        return !owner.isFinished && owner.getParentActivity() != null && owner.getCurrentAccount() == account &&
                UserConfig.getInstance(account).getClientUserId() == user;
    }

    public boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    public void show() {
        if (!valid() || isShowing())
            return;
        rows.clear();
        buttons.clear();
        installed.clear();
        progress.clear();
        blocked = true;
        Context context = owner.getParentActivity();
        content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setLayoutDirection(LocaleController.isRTL ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(24), 0, dp(16), 0);
        status = new TextView(context);
        status.setTextSize(14);
        status.setTextColor(Theme.getColor(Theme.key_dialogTextGray, owner.getResourceProvider()));
        header.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        retryButton = action(context);
        retryButton.setText(getString(R.string.Retry));
        retryButton.setOnClickListener(v -> {
            if (valid() && isShowing() && !blocked)
                retry.run();
        });
        header.addView(retryButton);
        content.addView(header);
        list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        scroller = new ScrollView(context);
        scroller.addView(list, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                                           ViewGroup.LayoutParams.WRAP_CONTENT));
        Rect visible = new Rect();
        owner.getFragmentView().getWindowVisibleDisplayFrame(visible);
        int available = visible.height() > 0 ? visible.height() : AndroidUtilities.displaySize.y;
        visibleRows = Math.max(1, Math.min(6, (int)((available * .72f - dp(88)) / dp(52))));
        content.addView(scroller,
                        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, visibleRows * dp(52)));
        dialog = new AlertDialog.Builder(context, owner.getResourceProvider())
                         .setTitle(getString(R.string.RovegramTranslationModels))
                         .setView(content)
                         .create();
        dialog.setCancelable(true);
        owner.showDialog(dialog, ignored -> dismissConfirmation());
    }

    private TextView action(Context context) {
        TextView button = new TextView(context);
        button.setTextSize(14);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        button.setMinWidth(dp(64));
        button.setMaxWidth(dp(116));
        button.setMaxLines(2);
        button.setPadding(dp(10), dp(6), dp(10), dp(6));
        button.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(6), 0, Theme.getColor(Theme.key_listSelector, owner.getResourceProvider())));
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host,
                                                          android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return button;
    }

    private Locale locale() {
        return LocaleController.getInstance().getCurrentLocale();
    }

    private LinearLayout row(String tag) {
        Context context = content.getContext();
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutDirection(LocaleController.isRTL ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        row.setPadding(dp(16), dp(2), dp(12), dp(2));
        row.setMinimumHeight(dp(52));
        TextView flag = new TextView(context);
        flag.setGravity(Gravity.CENTER);
        flag.setTextSize(20);
        // EmojiSpan inherits TextPaint alpha. Android's default secondary text color is translucent.
        flag.setTextColor(0xff000000);
        String country = RovegramTranslationModelCatalog.country(tag);
        String emoji = country == null ? "🌐" : LocaleController.getLanguageFlag(country);
        flag.setText(Emoji.replaceEmoji(emoji, flag.getPaint().getFontMetricsInt(), false));
        NotificationCenter.listenEmojiLoading(flag);
        flag.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(flag, new LinearLayout.LayoutParams(dp(36), dp(48)));
        TextView name = new TextView(context);
        name.setTextSize(16);
        name.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, owner.getResourceProvider()));
        name.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setText(RovegramTranslationModelCatalog.name(tag, locale()));
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ModelAction button = new ModelAction(context);
        button.setOnClickListener(v -> activate(tag));
        buttons.put(tag, button);
        row.addView(button, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return row;
    }

    public void update(Set<String> downloaded, boolean loading, boolean failed, boolean busy, String activeTag) {
        if (!valid() || !isShowing())
            return;
        installed.clear();
        installed.addAll(downloaded);
        this.loading = loading;
        this.failed = failed;
        this.busy = busy;
        this.activeTag = activeTag;
        blocked = loading || busy;
        status.setText(getString(loading ? R.string.Loading : R.string.RovegramTranslationError));
        ((View)status.getParent()).setVisibility(loading || failed ? View.VISIBLE : View.GONE);
        retryButton.setVisibility(failed ? View.VISIBLE : View.GONE);
        retryButton.setEnabled(!blocked);
        ArrayList<String> ordered = RovegramTranslationModelCatalog.ordered(supported, installed, locale());
        // Reuse existing rows; unchanged inventories do not disturb the native ScrollView position.
        for (int i = 0; i < ordered.size(); i++) {
            String tag = ordered.get(i);
            LinearLayout row = rows.get(tag);
            if (row == null) {
                row = row(tag);
                rows.put(tag, row);
            }
            if (list.indexOfChild(row) != i) {
                list.removeView(row);
                list.addView(row, i);
            }
        }
        bindActions();
    }

    public void setProgress(java.util.Map<String, RovegramModelDownloadProgress.Snapshot> snapshots) {
        if (!valid() || !isShowing())
            return;
        // Polling may return new snapshots with unchanged values; preserve idle controls and accessibility.
        if (progress.equals(snapshots))
            return;
        progress.clear();
        progress.putAll(snapshots);
        bindActions();
    }

    private void bindActions() {
        blocked = loading || busy || progress.keySet().stream().anyMatch(tag -> !installed.contains(tag));
        retryButton.setEnabled(!blocked);
        for (java.util.Map.Entry<String, ModelAction> entry : buttons.entrySet()) {
            String tag = entry.getKey();
            ModelAction button = entry.getValue();
            boolean downloaded = installed.contains(tag);
            RovegramModelDownloadProgress.Snapshot state = downloaded ? null : progress.get(tag);
            button.bind(downloaded, state != null || busy && tag.equals(activeTag), state, !blocked && !failed);
            if ("en".equals(tag)) {
                button.setEnabled(false);
                button.icon.setVisibility(View.VISIBLE);
                button.icon.setImageResource(R.drawable.msg_check_s);
                button.icon.setColorFilter(new PorterDuffColorFilter(
                        Theme.getColor(Theme.key_dialogIcon, owner.getResourceProvider()), PorterDuff.Mode.SRC_IN));
                button.percent.setVisibility(View.GONE);
                button.spinner.setVisibility(View.GONE);
                button.label = getString(R.string.RovegramTranslationBuiltIn);
                button.setTag("builtin");
            }
            button.setContentDescription(RovegramTranslationModelCatalog.name(tag, locale()) + ", " + button.label);
        }
    }

    private final class ModelAction extends FrameLayout {
        private final ImageView icon;
        private final TextView percent;
        private final RadialProgressView spinner;
        private String label;

        ModelAction(Context context) {
            super(context);
            setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    dp(6), 0, Theme.getColor(Theme.key_listSelector, owner.getResourceProvider())));
            icon = new ImageView(context);
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            addView(icon, LayoutHelper.createFrame(20, 20, Gravity.CENTER));
            percent = new TextView(context);
            percent.setTextSize(13);
            percent.setGravity(Gravity.CENTER);
            percent.setTextColor(Theme.getColor(Theme.key_dialogTextBlue, owner.getResourceProvider()));
            addView(percent, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            spinner = new RadialProgressView(context, owner.getResourceProvider());
            spinner.setSize(dp(22));
            addView(spinner, LayoutHelper.createFrame(24, 24, Gravity.CENTER));
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        }

        void bind(boolean downloaded, boolean active, RovegramModelDownloadProgress.Snapshot state, boolean enabled) {
            setEnabled(enabled);
            setAlpha(1f);
            boolean known = active && state != null && state.percent >= 0;
            boolean waiting = active && state != null && state.waiting && !known;
            icon.setVisibility(!active || waiting ? View.VISIBLE : View.GONE);
            percent.setVisibility(known ? View.VISIBLE : View.GONE);
            spinner.setVisibility(active && !known && !waiting ? View.VISIBLE : View.GONE);
            icon.setImageResource(waiting      ? R.drawable.msg_recent
                                  : downloaded ? R.drawable.msg_delete
                                               : R.drawable.msg_download);
            int color = active || !enabled ? Theme.key_dialogIcon
                        : downloaded       ? Theme.key_text_RedBold
                                           : Theme.key_dialogTextBlue;
            icon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(color, owner.getResourceProvider()),
                                                          PorterDuff.Mode.SRC_IN));
            if (known)
                percent.setText(String.format(locale(), "%d%%", state.percent));
            label = known ? percent.getText().toString()
                          : getString(active       ? R.string.Loading
                                      : downloaded ? R.string.Delete
                                                   : R.string.RovegramTranslationDownload);
            setTag(active ? "active" : downloaded ? "delete" : "download");
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setClassName(android.widget.Button.class.getName());
        }
    }

    private void activate(String tag) {
        if (!valid() || !isShowing() || blocked || confirmation != null || "en".equals(tag))
            return;
        if (!installed.contains(tag)) {
            // The owner synchronously enters busy state, then checks the fresh SDK inventory and budget.
            download.accept(tag);
            return;
        }
        final boolean[] accepted = {false};
        confirmation = new AlertDialog.Builder(owner.getParentActivity(), owner.getResourceProvider())
                               .setTitle(RovegramTranslationModelCatalog.name(tag, locale()))
                               .setMessage(getString(R.string.RovegramTranslationDeleteInfo))
                               .setNegativeButton(getString(R.string.Cancel), null)
                               .setPositiveButton(getString(R.string.Delete),
                                                  (d, which) -> {
                                                      if (!accepted[0] && valid() && isShowing() && !blocked &&
                                                          installed.contains(tag)) {
                                                          accepted[0] = true;
                                                          delete.accept(tag);
                                                      }
                                                  })
                               .setOnDismissListener(d -> {
                                   if (confirmation == d)
                                       confirmation = null;
                               })
                               .create();
        // This confirmation belongs to the manager. Replacing the fragment dialog would close the list.
        confirmation.show();
    }

    /** A full budget blocks a download; changing the configured cap remains an explicit settings action. */
    public void showModelLimit() {
        if (!valid() || !isShowing() || confirmation != null)
            return;
        confirmation = new AlertDialog.Builder(owner.getParentActivity(), owner.getResourceProvider())
                               .setTitle(getString(R.string.RovegramTranslationModelLimitTitle))
                               .setMessage(getString(R.string.RovegramTranslationModelLimit))
                               .setPositiveButton(getString(R.string.OK), null)
                               .setOnDismissListener(d -> {
                                   if (confirmation == d)
                                       confirmation = null;
                               })
                               .create();
        confirmation.show();
    }

    private void dismissConfirmation() {
        if (confirmation != null) {
            confirmation.dismiss();
            confirmation = null;
        }
    }

    public void dismiss() {
        dismissConfirmation();
        if (dialog != null) {
            dialog.dismiss();
            dialog = null;
        }
    }
}
