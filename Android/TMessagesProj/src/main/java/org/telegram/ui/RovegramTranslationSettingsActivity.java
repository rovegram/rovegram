package org.telegram.ui;

import static org.telegram.messenger.LocaleController.getString;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import java.util.ArrayList;
import java.util.Collections;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.RovegramLocalTranslator;
import org.telegram.messenger.RovegramTranslationPolicy;
import org.telegram.messenger.RovegramTranslationModelPolicy;
import org.telegram.messenger.RovegramTranslationSettings;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.RovegramSettingsValueCell;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;

/** Native settings and shared model inventory. No access to any account's messages. */
public class RovegramTranslationSettingsActivity extends UniversalFragment {
    private static final int ENGINE = 1, FALLBACK = 3, MODELS = 4, ABOUT = 5, CACHE = 7, MODEL_LIMIT = 8,
                             CONCURRENCY = 9;
    private final ArrayList<String> models = new ArrayList<>();
    private boolean loading, busy, modelLoadFailed;
    private final long modelOwner;
    private int inventoryGeneration;
    private Runnable inventoryTimeout;
    private String activeModelTag;
    private org.telegram.ui.Components.RovegramTranslationModelsDialog modelManager;
    private final org.telegram.ui.Components.RovegramSettingsScrollState scrollState =
            new org.telegram.ui.Components.RovegramSettingsScrollState("translation");
    private final org.telegram.ui.Components.RovegramChoiceMenu choiceMenu =
            new org.telegram.ui.Components.RovegramChoiceMenu();
    private int progressGeneration;
    private boolean hadProgress;
    private Runnable progressPoll;
    private int modelGeneration;
    private String modelStatus;
    private Runnable modelTimeout;

    public RovegramTranslationSettingsActivity(int account) {
        super();
        setCurrentAccount(account);
        modelOwner = getUserConfig().getClientUserId();
    }

    @Override
    public View createView(android.content.Context context) {
        View view = super.createView(context);
        // Offline model settings must retain their page title while Telegram reconnects.
        actionBar.setAllowOverlayTitle(false);
        actionBar.setTitle(getTitle());
        return view;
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
        return getString(R.string.RovegramTranslationSettings);
    }

    private String[] engines() {
        return new String[] {getString(R.string.RovegramTranslationAuto), getString(R.string.RovegramTranslationLocalOnly),
                             getString(R.string.RovegramTranslationOfficialOnly)};
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(RovegramSettingsValueCell.Factory.as(ENGINE, R.drawable.msg_settings,
                                                     getString(R.string.RovegramTranslationEngine),
                                                     engines()[RovegramTranslationSettings.mode(currentAccount)]));
        items.add(UItem.asShadow(null));
        if (RovegramTranslationSettings.mode(currentAccount) == RovegramTranslationPolicy.AUTO) {
            items.add(IconSwitch.as(FALLBACK, R.drawable.msg_retry, getString(R.string.RovegramTranslationFallback))
                              .setChecked(RovegramTranslationSettings.fallback(currentAccount)));
        }
        int concurrency = RovegramTranslationSettings.concurrency();
        items.add(RovegramSettingsValueCell.Factory.as(
                CONCURRENCY, R.drawable.msg_speed, getString(R.string.RovegramTranslationConcurrency),
                concurrency == 0 ? getString(R.string.RovegramTranslationConcurrencyAuto) : String.valueOf(concurrency)));
        items.add(UItem.asShadow(null));
        items.add(RovegramSettingsValueCell.Factory.as(MODELS, R.drawable.msg_download,
                                                     getString(R.string.RovegramTranslationModels),
                                                     busy ? modelStatus : String.valueOf(models.size())));
        int limit = RovegramTranslationSettings.modelLimit();
        items.add(RovegramSettingsValueCell.Factory.as(
                MODEL_LIMIT, R.drawable.msg_select, getString(R.string.RovegramTranslationModelLimitTitle),
                limit == RovegramTranslationModelPolicy.UNLIMITED ? getString(R.string.RovegramUnlimited)
                                                                : String.valueOf(limit)));
        items.add(UItem.asShadow(null));
        items.add(RovegramSettingsValueCell.Factory.as(
                CACHE, R.drawable.msg_clear, getString(R.string.RovegramTranslationCache),
                AndroidUtilities.formatFileSize(RovegramLocalTranslator.cacheBytes())));
        items.add(UItem.asButton(ABOUT, R.drawable.msg_info, getString(R.string.RovegramTranslationAbout)));
    }

    /** Page-local adapter for Telegram's existing icon-and-switch cell; no upstream adapter changes. */
    public static final class IconSwitch extends UItem.UItemFactory<TextCell> {
        static {
            setup(new IconSwitch());
        }

        public static UItem as(int id, int icon, CharSequence text) {
            UItem item = UItem.ofFactory(IconSwitch.class);
            item.id = id;
            item.iconResId = icon;
            item.text = text;
            return item;
        }

        @Override
        public TextCell createView(Context context, RecyclerListView listView, int account, int classGuid,
                                   Theme.ResourcesProvider resourcesProvider) {
            return new MultilineSwitchCell(context, resourcesProvider);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter,
                             UniversalRecyclerView listView) {
            ((MultilineSwitchCell)view).bind(item, divider);
        }
    }

    /** Keep translated switch labels inside the gap between the native icon and switch. */
    private static final class MultilineSwitchCell extends TextCell {
        private boolean divider;

        MultilineSwitchCell(Context context, Theme.ResourcesProvider colors) {
            super(context, 23, false, true, colors);
            getTextView().setMaxLines(Integer.MAX_VALUE);
        }

        void bind(UItem item, boolean divider) {
            this.divider = divider;
            setTextAndCheckAndIcon(item.text, item.checked, item.iconResId, divider);
            setEnabled(item.enabled);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            super.onMeasure(widthSpec, heightSpec);
            int width = MeasureSpec.getSize(widthSpec);
            ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams)getCheckBox().getLayoutParams();
            int switchSpace = getCheckBox().getMeasuredWidth() + dp(12) +
                              (LocaleController.isRTL ? margins.leftMargin : margins.rightMargin);
            int contentWidth = Math.max(0, width - dp(offsetFromImage) - switchSpace);
            getTextView().measure(MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY),
                                  MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int height = Math.max(dp(heightDp), getTextView().getMeasuredHeight() + dp(24));
            setMeasuredDimension(width, height + (divider ? 1 : 0));
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            super.onLayout(changed, left, top, right, bottom);
            int x = LocaleController.isRTL ? getCheckBox().getRight() + dp(12) : dp(offsetFromImage);
            int y = (bottom - top - getTextView().getMeasuredHeight()) / 2;
            getTextView().layout(x, y, x + getTextView().getMeasuredWidth(), y + getTextView().getMeasuredHeight());
        }
    }

    private void refresh() {
        if (listView != null)
            listView.adapter.update(true);
        if (modelManager != null)
            modelManager.update(new java.util.HashSet<>(models), loading, modelLoadFailed, busy, activeModelTag);
    }

    private boolean modelOwnerValid() {
        return !isFinished && getUserConfig().getClientUserId() == modelOwner;
    }

    @Override
    public void onResume() {
        super.onResume();
        loadModels();
        scrollState.apply(this, listView);
    }

    @Override
    public void onPause() {
        scrollState.cancel();
        choiceMenu.dismiss();
        stopProgressPolling();
        if (modelManager != null)
            modelManager.dismiss();
        super.onPause();
    }

    private void loadModels() {
        if (loading || !modelOwnerValid())
            return;
        loading = true;
        modelLoadFailed = false;
        final int request = ++inventoryGeneration;
        inventoryTimeout = () -> {
            if (finishInventory(request)) {
                modelLoadFailed = true;
                refresh();
            }
        };
        AndroidUtilities.runOnUIThread(inventoryTimeout, 30_000);
        refresh();
        RemoteModelManager.getInstance()
                .getDownloadedModels(TranslateRemoteModel.class)
                .addOnSuccessListener(result -> {
                    if (!finishInventory(request))
                        return;
                    models.clear();
                    for (TranslateRemoteModel model : result)
                        models.add(model.getLanguage());
                    Collections.sort(models);
                    refresh();
                })
                .addOnFailureListener(e -> {
                    if (!finishInventory(request))
                        return;
                    modelLoadFailed = true;
                    refresh();
                    error();
                });
    }

    private boolean finishInventory(int request) {
        if (!modelOwnerValid() || request != inventoryGeneration || !loading)
            return false;
        loading = false;
        inventoryGeneration++;
        if (inventoryTimeout != null)
            AndroidUtilities.cancelRunOnUIThread(inventoryTimeout);
        inventoryTimeout = null;
        return true;
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ENGINE) {
            choiceMenu.show(this, view, engines(), RovegramTranslationSettings.mode(currentAccount), null, which -> {
                RovegramTranslationSettings.setMode(currentAccount, which);
                refresh();
                toast(which == RovegramTranslationPolicy.AUTO         ? R.string.RovegramTranslationAutoHint
                      : which == RovegramTranslationPolicy.LOCAL_ONLY ? R.string.RovegramTranslationLocalHint
                                                                    : R.string.RovegramTranslationOfficialHint);
            });
        } else if (item.id == CONCURRENCY) {
            int[] choices = RovegramTranslationSettings.concurrencyChoices();
            String[] labels = new String[choices.length];
            int selected = 0;
            for (int i = 0; i < choices.length; i++) {
                labels[i] = choices[i] == 0 ? getString(R.string.RovegramTranslationConcurrencyAuto)
                                            : String.valueOf(choices[i]);
                if (choices[i] == RovegramTranslationSettings.concurrency())
                    selected = i;
            }
            choiceMenu.show(this, view, labels, selected, null, which -> {
                RovegramTranslationSettings.setConcurrency(choices[which]);
                refresh();
                if (choices[which] == 0)
                    toast(R.string.RovegramTranslationConcurrencyAutoInfo);
                else
                    org.telegram.ui.Components.RovegramSettingsFeedback.show(
                            this, org.telegram.messenger.LocaleController.formatString(
                                          R.string.RovegramTranslationConcurrencyInfo, choices[which]));
            });
        } else if (item.id == MODEL_LIMIT) {
            int[] choices = RovegramTranslationModelPolicy.choices();
            String[] labels = new String[choices.length];
            int selected = -1;
            for (int i = 0; i < choices.length; i++) {
                labels[i] = choices[i] == RovegramTranslationModelPolicy.UNLIMITED ? getString(R.string.RovegramUnlimited)
                                                                                 : String.valueOf(choices[i]);
                if (choices[i] == RovegramTranslationSettings.modelLimit()) {
                    selected = i;
                }
            }
            choiceMenu.show(this, view, labels, selected, null, which -> {
                RovegramTranslationSettings.setModelLimit(choices[which]);
                refresh();
            });
        } else if (item.id == FALLBACK) {
            RovegramTranslationSettings.setFallback(currentAccount, !RovegramTranslationSettings.fallback(currentAccount));
            refresh();
        } else if (item.id == MODELS)
            showModels();
        else if (item.id == CACHE) {
            showDialog(new AlertDialog.Builder(getParentActivity())
                               .setTitle(getString(R.string.RovegramTranslationCache))
                               .setMessage(getString(R.string.RovegramTranslationCacheInfo))
                               .setNegativeButton(getString(R.string.Cancel), null)
                               .setPositiveButton(getString(R.string.ClearCache),
                                                  (dialog, which) -> {
                                                      RovegramLocalTranslator.clearMemory();
                                                      refresh();
                                                  })
                               .create());
        } else if (item.id == ABOUT) {
            showAbout(this);
        }
    }

    public static void showAbout(org.telegram.ui.ActionBar.BaseFragment fragment) {
        if (fragment.getParentActivity() == null)
            return;
        fragment.showDialog(new AlertDialog.Builder(fragment.getParentActivity())
                               .setTitle(getString(R.string.RovegramTranslationAbout))
                               .setMessage(getString(R.string.RovegramTranslationPolicyInfo) + "\n\n" +
                                           getString(R.string.RovegramTranslationQualityInfo) + "\n\n" +
                                           getString(R.string.RovegramTranslationDisclaimer))
                               .setPositiveButton(getString(R.string.OK), null)
                               .setNeutralButton(getString(R.string.RovegramTranslationLearnMore),
                                                 (dialog, which)
                                                         -> Browser.openUrl(fragment.getParentActivity(),
                                                                            "https://cloud.google.com/translate"))
                               .create());
    }

    private void showModels() {
        if (!modelOwnerValid() || getParentActivity() == null)
            return;
        if (modelManager != null && modelManager.isShowing())
            return;
        modelManager = new org.telegram.ui.Components.RovegramTranslationModelsDialog(
                this, new ArrayList<>(TranslateLanguage.getAllLanguages()), this::downloadModel, this::deleteModel,
                this::loadModels);
        modelManager.show();
        startProgressPolling();
        // Requery the shared SDK inventory each time; another account may have changed it.
        loadModels();
        refresh();
    }

    private void startProgressPolling() {
        stopProgressPolling();
        final int request = ++progressGeneration;
        final java.util.ArrayList<String> tags = new java.util.ArrayList<>(TranslateLanguage.getAllLanguages());
        progressPoll = new Runnable() {
            @Override
            public void run() {
                if (request != progressGeneration || !modelOwnerValid() || modelManager == null ||
                    !modelManager.isShowing())
                    return;
                org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                    java.util.Map<String, org.telegram.messenger.RovegramModelDownloadProgress.Snapshot> snapshot =
                            org.telegram.messenger.RovegramModelDownloadProgress.read(
                                    org.telegram.messenger.ApplicationLoader.applicationContext, tags);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (request != progressGeneration || !modelOwnerValid() || modelManager == null ||
                            !modelManager.isShowing())
                            return;
                        modelManager.setProgress(snapshot);
                        if (hadProgress && snapshot.isEmpty())
                            loadModels();
                        hadProgress = !snapshot.isEmpty();
                        AndroidUtilities.runOnUIThread(this, 1000);
                    });
                });
            }
        };
        AndroidUtilities.runOnUIThread(progressPoll);
    }

    private void stopProgressPolling() {
        progressGeneration++;
        hadProgress = false;
        if (progressPoll != null)
            AndroidUtilities.cancelRunOnUIThread(progressPoll);
        progressPoll = null;
    }

    private String language(String tag) {
        return org.telegram.messenger.RovegramTranslationModelCatalog.name(
                tag, org.telegram.messenger.LocaleController.getInstance().getCurrentLocale());
    }

    private void downloadModel(String tag) {
        if (busy || !modelOwnerValid())
            return;
        if (!RovegramLocalTranslator.beginModelManagement()) {
            toast(R.string.RovegramTranslationPreparing);
            return;
        }
        int generation = beginModelOperation(tag);
        RemoteModelManager.getInstance()
                .getDownloadedModels(TranslateRemoteModel.class)
                .addOnSuccessListener(result -> {
                    if (!modelOwnerValid() || generation != modelGeneration) {
                        RovegramLocalTranslator.endModelManagement();
                        return;
                    }
                    if (!RovegramLocalTranslator.canAddModel(result, tag)) {
                        RovegramLocalTranslator.endModelManagement();
                        finishModelOperation(generation);
                        if (modelManager != null)
                            modelManager.showModelLimit();
                        return;
                    }
                    boolean missing = result.stream().noneMatch(model -> tag.equals(model.getLanguage()));
                    startModelDownload(tag, generation, missing);
                })
                .addOnFailureListener(e -> {
                    RovegramLocalTranslator.endModelManagement();
                    if (finishModelOperation(generation))
                        error();
                });
    }

    private void startModelDownload(String tag, int generation, boolean missing) {
        com.google.mlkit.common.model.DownloadConditions.Builder conditions =
                new com.google.mlkit.common.model.DownloadConditions.Builder();
        if (!missing || !RovegramLocalTranslator.notifyFirstModelDownload())
            toast(R.string.RovegramTranslationPreparing);
        // ML Kit owns this explicitly requested device-wide download, even after leaving the page.
        RemoteModelManager.getInstance()
                .download(new TranslateRemoteModel.Builder(tag).build(), conditions.build())
                .addOnCompleteListener(task -> {
                    RovegramLocalTranslator.endModelManagement();
                    boolean current = finishModelOperation(generation);
                    if (!modelOwnerValid())
                        return;
                    loadModels();
                    if (current) {
                        if (task.isSuccessful())
                            toast(R.string.RovegramTranslationModelReady);
                        else
                            error();
                    }
                });
    }

    private void deleteModel(String tag) {
        if (busy || !modelOwnerValid())
            return;
        if (!RovegramLocalTranslator.beginModelManagement()) {
            toast(R.string.RovegramTranslationPreparing);
            return;
        }
        int generation = beginModelOperation(tag);
        RemoteModelManager.getInstance()
                .deleteDownloadedModel(new TranslateRemoteModel.Builder(tag).build())
                .addOnCompleteListener(task -> {
                    RovegramLocalTranslator.endModelManagement();
                    boolean current = finishModelOperation(generation);
                    if (!modelOwnerValid())
                        return;
                    loadModels();
                    if (current && !task.isSuccessful())
                        error();
                });
    }

    private int beginModelOperation(String tag) {
        busy = true;
        activeModelTag = tag;
        modelStatus = language(tag) + "…";
        int generation = ++modelGeneration;
        refresh();
        modelTimeout = () -> {
            if (finishModelOperation(generation))
                error();
        };
        AndroidUtilities.runOnUIThread(modelTimeout, 120_000);
        return generation;
    }

    private boolean finishModelOperation(int generation) {
        if (!modelOwnerValid() || generation != modelGeneration || !busy)
            return false;
        busy = false;
        activeModelTag = null;
        modelGeneration++;
        if (modelTimeout != null)
            AndroidUtilities.cancelRunOnUIThread(modelTimeout);
        modelTimeout = null;
        refresh();
        return true;
    }

    @Override
    public void onBecomeFullyHidden() {
        choiceMenu.dismiss();
        stopProgressPolling();
        if (modelManager != null)
            modelManager.dismiss();
        super.onBecomeFullyHidden();
    }

    @Override
    public void onFragmentDestroy() {
        scrollState.cancel();
        choiceMenu.dismiss();
        stopProgressPolling();
        if (modelManager != null)
            modelManager.dismiss();
        inventoryGeneration++;
        if (inventoryTimeout != null)
            AndroidUtilities.cancelRunOnUIThread(inventoryTimeout);
        if (modelTimeout != null)
            AndroidUtilities.cancelRunOnUIThread(modelTimeout);
        modelGeneration++;
        super.onFragmentDestroy();
    }

    private void error() {
        toast(R.string.RovegramTranslationError);
    }

    private void toast(int text) {
        org.telegram.ui.Components.RovegramSettingsFeedback.show(this, text);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
