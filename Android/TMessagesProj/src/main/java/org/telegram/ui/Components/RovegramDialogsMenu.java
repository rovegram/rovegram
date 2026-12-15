package org.telegram.ui.Components;

import static org.telegram.messenger.LocaleController.getString;

import android.os.Bundle;
import android.view.View;

import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Adapters.DialogsAdapter;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.SessionsActivity;

/** Home-list shortcuts only. Native screens retain permissions, account data and protocol handling. */
public final class RovegramDialogsMenu {
    private ItemOptions menu;
    private int generation;
    private boolean chosen;

    public ItemOptions create(BaseFragment owner, View anchor) {
        if (owner.isFinished || owner.getParentActivity() == null || anchor == null || !anchor.isAttachedToWindow() ||
            menu != null && menu.isShown()) {
            return null;
        }
        generation++;
        chosen = false;
        menu = ItemOptions.makeOptions(owner, anchor);
        return menu;
    }

    public void addShortcuts(ItemOptions options, BaseFragment owner, Runnable newChat, Runnable downloads) {
        options.add(R.drawable.msg_edit, getString(R.string.NewMessageTitle), action(owner, newChat));
        options.add(R.drawable.msg_qrcode, getString(R.string.AuthAnotherClient), action(owner, () -> {
                        SessionsActivity sessions = new SessionsActivity(0).setOpenQrLogin();
                        sessions.setCurrentAccount(owner.getCurrentAccount());
                        owner.presentFragment(sessions);
                    }));
        options.addGap();
        options.add(R.drawable.outline_saved_24, getString(R.string.SavedMessages), action(owner, () -> {
                        Bundle args = new Bundle();
                        args.putLong("user_id", UserConfig.getInstance(owner.getCurrentAccount()).getClientUserId());
                        ChatActivity saved = new ChatActivity(args);
                        saved.setCurrentAccount(owner.getCurrentAccount());
                        owner.presentFragment(saved);
                    }));
        options.add(R.drawable.msg_archive, getString(R.string.ArchivedChats), action(owner, () -> {
                        Bundle args = new Bundle();
                        args.putInt("folderId", 1);
                        DialogsActivity archive = new DialogsActivity(args);
                        archive.setCurrentAccount(owner.getCurrentAccount());
                        owner.presentFragment(archive);
                    }));
        options.add(R.drawable.msg_download, getString(R.string.DownloadsTabs), action(owner, downloads));
    }

    public void addEnd(ItemOptions options, BaseFragment owner, Runnable scrollToEnd) {
        options.addGap();
        options.add(R.drawable.msg_go_down, getString(R.string.RovegramScrollToListEnd), action(owner, scrollToEnd));
    }

    private Runnable action(BaseFragment owner, Runnable action) {
        int request = generation;
        int account = owner.getCurrentAccount();
        return () -> {
            if (!chosen && request == generation && !owner.isFinished && owner.getCurrentAccount() == account) {
                chosen = true;
                action.run();
            }
        };
    }

    /** Ignore loading/empty/contact footers; paging stays owned by the native list's scroll listener. */
    public static int lastDialogPosition(RecyclerView.Adapter<?> adapter) {
        for (int i = adapter.getItemCount() - 1; i >= 0; i--) {
            int type = adapter.getItemViewType(i);
            if (type == DialogsAdapter.VIEW_TYPE_DIALOG || type == DialogsAdapter.VIEW_TYPE_DIALOG_COMMUNITY) {
                return i;
            }
        }
        return RecyclerView.NO_POSITION;
    }

    public void dismiss() {
        generation++;
        if (menu != null) {
            menu.dismiss();
            menu = null;
        }
    }
}
