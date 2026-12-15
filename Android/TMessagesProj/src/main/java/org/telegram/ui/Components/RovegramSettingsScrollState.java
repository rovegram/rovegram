package org.telegram.ui.Components;

import android.os.Bundle;
import android.view.View;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;

/**
 * Saved viewport for product settings only; no preference or
 * background-operation restoration.
 */
public final class RovegramSettingsScrollState {
    private static final String KEY = "rove.settings.scroll";
    private final String page;
    private Bundle restored;
    private UniversalRecyclerView postedList;
    private Runnable pending;
    private int generation;

    public RovegramSettingsScrollState(String page) {
        this.page = page;
    }

    public void save(BaseFragment owner, UniversalRecyclerView list, Bundle state) {
        if (restored != null && restored.getInt("account", -1) == owner.getCurrentAccount() &&
            restored.getLong("owner") != 0 && restored.getLong("owner") == owner.getUserConfig().getClientUserId()) {
            state.putBundle(KEY, new Bundle(restored));
            return;
        }
        if (list == null || list.layoutManager == null || owner.getUserConfig().getClientUserId() == 0)
            return;
        int position = list.layoutManager.findFirstVisibleItemPosition();
        View anchor = list.layoutManager.findViewByPosition(position);
        UItem item = list.adapter.getItem(position);
        if (anchor == null || item == null)
            return;
        Bundle value = new Bundle();
        value.putInt("schema", 1);
        value.putString("page", page);
        value.putInt("account", owner.getCurrentAccount());
        value.putLong("owner", owner.getUserConfig().getClientUserId());
        value.putInt("position", position);
        value.putInt("item", item.id);
        value.putFloat("offset", (anchor.getTop() - list.getPaddingTop()) / AndroidUtilities.density);
        state.putBundle(KEY, value);
    }

    public void restore(BaseFragment owner, Bundle state) {
        cancel();
        restored = null;
        Bundle value = state == null ? null : state.getBundle(KEY);
        if (value == null || value.getInt("schema") != 1 || !page.equals(value.getString("page")) ||
            value.getInt("account", -1) != owner.getCurrentAccount() || value.getLong("owner") == 0 ||
            value.getLong("owner") != owner.getUserConfig().getClientUserId())
            return;
        restored = new Bundle(value);
    }

    public void apply(BaseFragment owner, UniversalRecyclerView list) {
        cancel();
        Bundle value = restored;
        if (value == null || list == null)
            return;
        View root = owner.getFragmentView();
        int request = generation;
        postedList = list;
        pending = () -> {
            pending = null;
            postedList = null;
            if (request != generation || owner.isFinished || owner.getFragmentView() != root ||
                !list.isAttachedToWindow() || !list.isShown() ||
                owner.getCurrentAccount() != value.getInt("account", -1) ||
                owner.getUserConfig().getClientUserId() != value.getLong("owner"))
                return;
            int count = list.adapter.getItemCount();
            if (count == 0 || list.layoutManager == null)
                return;
            int position = Math.max(0, Math.min(count - 1, value.getInt("position")));
            int itemId = value.getInt("item");
            if (itemId != 0) {
                for (int i = 0; i < count; i++) {
                    UItem item = list.adapter.getItem(i);
                    if (item != null && item.id == itemId) {
                        position = i;
                        break;
                    }
                }
            }
            float offset = value.getFloat("offset");
            if (Float.isNaN(offset) || Float.isInfinite(offset))
                offset = 0;
            offset = Math.max(-1000, Math.min(1000, offset));
            list.layoutManager.scrollToPositionWithOffset(position, Math.round(offset * AndroidUtilities.density));
            restored = null;
        };
        list.post(pending);
    }

    /**
     * A hidden page must not accept a delayed viewport callback; a later resume
     * can retry.
     */
    public void cancel() {
        generation++;
        if (postedList != null && pending != null)
            postedList.removeCallbacks(pending);
        postedList = null;
        pending = null;
    }
}
