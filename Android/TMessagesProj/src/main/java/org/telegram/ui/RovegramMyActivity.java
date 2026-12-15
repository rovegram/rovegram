package org.telegram.ui;

import android.content.Context;
import android.os.Bundle;
import android.view.View;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.Components.RovegramSettingsScrollState;

/** The official settings page is the My root; profile is a child page. */
public class RovegramMyActivity extends SettingsActivity {
    public interface AccountSelector {
        boolean open(View anchor);
    }

    private final AccountSelector selector;
    private final RovegramSettingsScrollState scrollState = new RovegramSettingsScrollState("my");

    public RovegramMyActivity(AccountSelector selector) {
        super(rootArguments());
        this.selector = selector;
    }

    private static Bundle rootArguments() {
        Bundle args = new Bundle();
        args.putBoolean("hasMainTabs", true);
        return args;
    }

    @Override
    public void saveSelfArgs(Bundle state) {
        super.saveSelfArgs(state);
        scrollState.save(this, getSettingsListView(), state);
    }

    @Override
    public void restoreSelfArgs(Bundle state) {
        super.restoreSelfArgs(state);
        scrollState.restore(this, state);
    }

    @Override
    public void onResume() {
        super.onResume();
        scrollState.apply(this, getSettingsListView());
    }

    @Override
    public void onPause() {
        scrollState.cancel();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        scrollState.cancel();
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        View view = super.createView(context);
        simpleActionBar.setTitle(LocaleController.getString(R.string.RovegramMy));
        return view;
    }

    @Override
    protected boolean showSettingsSearch() {
        return false;
    }

    @Override
    protected boolean onSettingsMoreClick(View anchor) {
        return selector.open(anchor);
    }

    @Override
    protected boolean onIdentityClick() {
        Bundle args = new Bundle();
        args.putLong("user_id", getUserConfig().getClientUserId());
        args.putBoolean("my_profile", true);
        args.putBoolean((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_from_my"), true);
        ProfileActivity profile = new ProfileActivity(args);
        profile.setCurrentAccount(currentAccount);
        presentFragment(profile);
        return true;
    }
}
