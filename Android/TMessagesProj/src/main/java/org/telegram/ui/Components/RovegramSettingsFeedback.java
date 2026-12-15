package org.telegram.ui.Components;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;

/** Short, fully wrapped native feedback; Android text toasts truncate after two lines. */
public final class RovegramSettingsFeedback {
    private RovegramSettingsFeedback() {}

    /** Deliver only to the visible account that started this batch; notifications cover background work. */
    public static void showSaveResult(int account, long accountOwner, int saved, int failed) {
        AndroidUtilities.runOnUIThread(() -> {
            if (account < 0 || accountOwner == 0 || ApplicationLoader.mainInterfacePaused ||
                UserConfig.getInstance(account).getClientUserId() != accountOwner)
                return;
            BaseFragment fragment = LaunchActivity.getLastFragment();
            if (fragment != null && fragment.getCurrentAccount() == account)
                show(fragment, LocaleController.formatString(R.string.RovegramBatchSaveResult, saved, failed));
        });
    }

    public static void show(BaseFragment owner, int text) {
        show(owner, LocaleController.getString(text));
    }

    public static void show(BaseFragment owner, CharSequence text) {
        if (owner.isFinished || owner.getParentActivity() == null || owner.getFragmentView() == null ||
            !owner.getFragmentView().isAttachedToWindow())
            return;
        Bulletin bulletin = BulletinFactory.of(owner).createSimpleBulletin(R.raw.info, text, 8);
        Bulletin.LottieLayout layout = (Bulletin.LottieLayout)bulletin.getLayout();
        layout.textView.setEllipsize(null);
        layout.textView.setMaxLines(Integer.MAX_VALUE);
        bulletin.show();
    }
}
