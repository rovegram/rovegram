package org.telegram.messenger;

import android.content.SharedPreferences;
import org.telegram.tgnet.TLRPC;
import org.telegram.messenger.support.LongSparseIntArray;
import java.util.List;

/** Local ordering, isolated from server pin quotas and per-account storage. */
public final class RovegramLocalPins {
    private final SharedPreferences prefs;

    public RovegramLocalPins(int account) {
        prefs = ApplicationLoader.applicationContext.getSharedPreferences((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_pins_") + account, 0);
    }

    public void apply(List<TLRPC.Dialog> dialogs) {
        // Import pins as dialogs arrive (cache and network may arrive separately).
        // A local unpin writes an explicit zero, which a later server update cannot replace.
        SharedPreferences.Editor editor = null;
        for (TLRPC.Dialog d : dialogs)
            if (!(d instanceof TLRPC.TL_dialogFolder) && d.pinned && !prefs.contains("p_" + d.id)) {
                if (editor == null)
                    editor = prefs.edit();
                editor.putInt("p_" + d.id, Math.max(1, d.pinnedNum));
            }
        if (editor != null)
            editor.apply();
        for (TLRPC.Dialog d : dialogs)
            if (!(d instanceof TLRPC.TL_dialogFolder)) {
                d.pinnedNum = prefs.getInt("p_" + d.id, 0);
                d.pinned = d.pinnedNum != 0;
            }
    }

    public void pin(List<TLRPC.Dialog> dialogs, TLRPC.Dialog dialog, boolean pin) {
        apply(dialogs);
        int max = 0;
        for (TLRPC.Dialog d : dialogs)
            max = Math.max(max, d.pinnedNum);
        dialog.pinnedNum = pin ? max + 1 : 0;
        dialog.pinned = pin;
        prefs.edit().putInt("p_" + dialog.id, dialog.pinnedNum).apply();
    }

    public void saveOrder(List<TLRPC.Dialog> dialogs) {
        SharedPreferences.Editor editor = prefs.edit();
        for (TLRPC.Dialog d : dialogs)
            if (!(d instanceof TLRPC.TL_dialogFolder))
                editor.putInt("p_" + d.id, d.pinned ? d.pinnedNum : 0);
        editor.apply();
    }

    public void applyFilter(MessagesController.DialogFilter filter) {
        ensureCloudPins(filter);
        String prefix = "f_" + filter.id + "_";
        if (!prefs.getBoolean(prefix + "init", false)) {
            saveFilter(filter);
            return;
        }
        filter.pinnedDialogs.clear();
        for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet())
            if (entry.getKey().startsWith(prefix) && !entry.getKey().equals(prefix + "init")) {
                try {
                    filter.pinnedDialogs.put(Long.parseLong(entry.getKey().substring(prefix.length())),
                                             (Integer)entry.getValue());
                } catch (RuntimeException ignored) {}
            }
    }

    public void saveFilter(MessagesController.DialogFilter filter) {
        ensureCloudPins(filter);
        String prefix = "f_" + filter.id + "_";
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : prefs.getAll().keySet())
            if (key.startsWith(prefix))
                editor.remove(key);
        editor.putBoolean(prefix + "init", true);
        for (int i = 0; i < filter.pinnedDialogs.size(); i++)
            editor.putInt(prefix + filter.pinnedDialogs.keyAt(i), filter.pinnedDialogs.valueAt(i));
        editor.apply();
    }

    // The DB contains the locally ordered filter after onFilterUpdate. Keep a separate
    // snapshot so editing a folder after restarting cannot upload unlimited local pins.
    public void ensureCloudPins(MessagesController.DialogFilter filter) {
        if (filter.cloudPinnedDialogs != null)
            return;
        String prefix = "cloud_" + filter.id + "_";
        if (!prefs.getBoolean(prefix + "init", false)) {
            filter.cloudPinnedDialogs = filter.pinnedDialogs.clone();
            SharedPreferences.Editor editor = prefs.edit().putBoolean(prefix + "init", true);
            for (int i = 0; i < filter.cloudPinnedDialogs.size(); i++)
                editor.putInt(prefix + filter.cloudPinnedDialogs.keyAt(i), filter.cloudPinnedDialogs.valueAt(i));
            editor.apply();
        } else {
            filter.cloudPinnedDialogs = new LongSparseIntArray();
            for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet())
                if (entry.getKey().startsWith(prefix) && !entry.getKey().equals(prefix + "init")) {
                    try {
                        filter.cloudPinnedDialogs.put(Long.parseLong(entry.getKey().substring(prefix.length())),
                                                      (Integer)entry.getValue());
                    } catch (RuntimeException ignored) {}
                }
        }
    }

    public void recordCloudPins(TLRPC.DialogFilter filter) {
        LongSparseIntArray pins = new LongSparseIntArray();
        for (int i = 0; i < filter.pinned_peers.size(); i++) {
            TLRPC.InputPeer peer = filter.pinned_peers.get(i);
            long id = peer.user_id != 0 ? peer.user_id : -(peer.chat_id != 0 ? peer.chat_id : peer.channel_id);
            pins.put(id, i);
        }
        saveCloudPins(filter.id, pins);
    }

    public void saveCloudPins(int id, LongSparseIntArray pins) {
        String prefix = "cloud_" + id + "_";
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : prefs.getAll().keySet())
            if (key.startsWith(prefix))
                editor.remove(key);
        editor.putBoolean(prefix + "init", true);
        for (int i = 0; i < pins.size(); i++)
            editor.putInt(prefix + pins.keyAt(i), pins.valueAt(i));
        editor.apply();
    }

    public void removeFilter(int id) {
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : prefs.getAll().keySet())
            if (key.startsWith("f_" + id + "_") || key.startsWith("cloud_" + id + "_"))
                editor.remove(key);
        editor.apply();
    }
}
