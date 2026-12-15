package org.telegram.ui.Components;

import android.graphics.Paint;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.ui.ActionBar.BaseFragment;

/** One native anchored choice menu per settings page; dismissed with its owner. */
public final class RovegramChoiceMenu {
    private ItemOptions menu;
    private int generation;

    public void show(BaseFragment fragment, View anchor, CharSequence[] labels, int selected, CharSequence footer,
                     java.util.function.IntConsumer onChoose) {
        if (fragment.isFinished || fragment.getParentActivity() == null || anchor == null ||
            !anchor.isAttachedToWindow() || labels.length == 0)
            return;
        if (menu != null && menu.isShown())
            return;
        android.app.Dialog dialog = fragment.getVisibleDialog();
        // A control inside a bottom sheet belongs to that window, not the fragment's overlay.
        if (dialog != null && dialog.getWindow() != null && anchor.getRootView() == dialog.getWindow().getDecorView()) {
            menu = ItemOptions.makeOptions((ViewGroup)anchor.getRootView(), fragment.getResourceProvider(), anchor,
                                           false, false, true);
        } else
            menu = ItemOptions.makeOptions(fragment, anchor);
        // Measure in the owning window: split screen and a sheet can be narrower than the display.
        Rect visible = new Rect();
        anchor.getWindowVisibleDisplayFrame(visible);
        int availableWidth = Math.min(anchor.getRootView().getWidth(), visible.width());
        int availableHeight = Math.min(anchor.getRootView().getHeight(), visible.height());
        int horizontalMargin = AndroidUtilities.dp(32);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(AndroidUtilities.dp(16));
        // Option text owns the width; settings explanations live on the settings page.
        boolean checkable = selected >= 0;
        int contentPadding = checkable ? 76 : 32;
        int desiredWidth = AndroidUtilities.dp(footer == null ? (checkable ? 104 : 88) : 224);
        for (CharSequence label : labels) {
            desiredWidth = Math.max(desiredWidth, (int)Math.ceil(paint.measureText(label.toString())) +
                                                          AndroidUtilities.dp(contentPadding));
        }
        int widthDp =
                Math.max(1, (int)(Math.min(AndroidUtilities.dp(280),
                                           Math.min(desiredWidth, Math.max(1, availableWidth - horizontalMargin))) /
                                  AndroidUtilities.density));
        menu.setMinWidth(widthDp)
                .setMaxHeight(Math.max(1, availableHeight - AndroidUtilities.dp(32)))
                .setGravity(LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT);
        // Keep Telegram's theme-dependent dimming and native scroll/selection behaviour.
        final int request = ++generation;
        final int account = fragment.getCurrentAccount();
        final boolean[] chosen = {false};
        for (int i = 0; i < labels.length; i++) {
            final int choice = i;
            Runnable action = () -> {
                if (!chosen[0] && request == generation && !fragment.isFinished &&
                    fragment.getCurrentAccount() == account && anchor.isAttachedToWindow()) {
                    chosen[0] = true;
                    onChoose.accept(choice);
                }
            };
            if (checkable)
                menu.addChecked(selected == i, labels[i], action);
            else
                menu.add(labels[i], action);
            menu.getLast().setPadding(AndroidUtilities.dp(12), 0, AndroidUtilities.dp(12), 0);
            if (paint.measureText(labels[i].toString()) > AndroidUtilities.dp(widthDp - contentPadding))
                menu.makeMultiline(false);
        }
        if (footer != null)
            menu.addText(footer, 12, AndroidUtilities.dp(widthDp));
        menu.show();
    }

    public void dismiss() {
        generation++;
        if (menu != null) {
            menu.dismiss();
            menu = null;
        }
    }
}
