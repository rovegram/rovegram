package org.telegram.ui.Components;

import static org.telegram.messenger.LocaleController.getString;

import org.telegram.messenger.RovegramTranslationSettings;
import org.telegram.messenger.R;
import org.telegram.messenger.TranslateController;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

/** Native banner/menu share one explicit model-download consent boundary. */
public final class RovegramChatTranslationUI {
    private RovegramChatTranslationUI() {}

    public static void toggleMessage(BaseFragment fragment, org.telegram.messenger.MessageObject message) {
        if (message == null || fragment.isFinished || fragment.getCurrentAccount() != message.currentAccount)
            return;
        int account = fragment.getCurrentAccount();
        org.telegram.messenger.RovegramMessageTranslation translations =
                org.telegram.messenger.MessagesController.getInstance(account)
                        .getTranslateController()
                        .inlineTranslations();
        Runnable apply = () -> {
            if (!fragment.isFinished && fragment.getCurrentAccount() == account)
                translations.toggle(message);
        };
        if (translations.isShowing(message) || !translations.needsConsent(message) ||
            RovegramTranslationSettings.modelConsent(account)) {
            apply.run();
            return;
        }
        if (fragment.getParentActivity() == null)
            return;
        long owner = UserConfig.getInstance(account).getClientUserId();
        fragment.showDialog(
                new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                        .setTitle(getString(R.string.RovegramTranslationModels))
                        .setMessage(getString(R.string.RovegramTranslationConsent))
                        .setNegativeButton(getString(R.string.Cancel), null)
                        .setPositiveButton(getString(R.string.RovegramTranslationDownload),
                                           (dialog, which) -> {
                                               if (owner != UserConfig.getInstance(account).getClientUserId() ||
                                                   fragment.isFinished)
                                                   return;
                                               RovegramTranslationSettings.approveModels(account);
                                               apply.run();
                                           })
                        .create());
    }

    public static void toggle(BaseFragment fragment, long dialogId, boolean enable) {
        int account = fragment.getCurrentAccount();
        TranslateController controller =
                org.telegram.messenger.MessagesController.getInstance(account).getTranslateController();
        Runnable apply = () -> {
            if (fragment.isFinished)
                return;
            controller.toggleTranslatingDialog(dialogId, enable);
        };
        if (!enable || !controller.useLocalChatTranslation() || RovegramTranslationSettings.modelConsent(account)) {
            apply.run();
            return;
        }
        if (fragment.getParentActivity() == null)
            return;
        long owner = UserConfig.getInstance(account).getClientUserId();
        fragment.showDialog(
                new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                        .setTitle(getString(R.string.RovegramTranslationModels))
                        .setMessage(getString(R.string.RovegramTranslationConsent))
                        .setNegativeButton(getString(R.string.Cancel), null)
                        .setPositiveButton(getString(R.string.RovegramTranslationDownload),
                                           (dialog, which) -> {
                                               if (owner != UserConfig.getInstance(account).getClientUserId() ||
                                                   fragment.isFinished)
                                                   return;
                                               RovegramTranslationSettings.approveModels(account);
                                               apply.run();
                                           })
                        .create());
    }
}
