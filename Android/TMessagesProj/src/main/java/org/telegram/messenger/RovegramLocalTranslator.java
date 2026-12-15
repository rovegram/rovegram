package org.telegram.messenger;

import android.app.ActivityManager;
import android.content.Context;
import android.os.SystemClock;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentifier;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** UI-thread coordinator; bounded native workers, serial model preparation, account-keyed cache. */
public final class RovegramLocalTranslator {
    private static long lastModelLimitNotice = -30_000;

    public enum Stage { IDENTIFYING, NEEDS_MODELS, PREPARING, TRANSLATING }

    public interface Callback {
        void stage(Stage stage);
        void success(String text);
        void error(boolean unsupported);
    }
    private static final int MAX_WAITING = 32;
    private static final Slot[] slots = {new Slot(0), new Slot(1), new Slot(2), new Slot(3),
                                         new Slot(4), new Slot(5), new Slot(6), new Slot(7)};
    private static final ArrayDeque<RovegramLocalTranslator> waiting = new ArrayDeque<>();
    private static final RovegramTranslationCache cache = new RovegramTranslationCache(SystemClock::elapsedRealtime);
    private static RovegramLocalTranslator preparing;
    private static RovegramLocalTranslator bootstrap;
    private static boolean nativeReady;
    private static boolean managingModels, modelDownloadPending, draining;
    private static long cacheGeneration;
    private static volatile Runnable presentationCleanup;

    public static void setPresentationCleanup(Runnable cleanup) {
        presentationCleanup = cleanup;
    }

    private static int parallelLimit;
    private static final Runnable expireCache = cache::prune;

    private static final class Slot {
        final int index;
        Translator warm;
        ExecutorService executor;
        String pair;
        boolean prepared, discard;
        RovegramLocalTranslator request;
        final Runnable idleRelease = () -> {
            if (request == null)
                closeWarm(this);
        };

        Slot(int index) {
            this.index = index;
        }
    }

    private final int account;
    private final boolean installedModelsOnly;
    private final long owner;
    private final long generation = cacheGeneration;
    private Callback callback;
    private final String source, target;
    private String text, cacheKey;
    private LanguageIdentifier identifier;
    private Slot slot;
    private boolean done, nativePending, released;
    private final Runnable timeout = () -> {
        // A UI timeout cannot cancel an uncancellable SDK task or create an extra native worker.
        if (!done)
            finish(null, false);
    };

    private RovegramLocalTranslator(int account, String text, String source, String target,
                                  Callback callback, boolean installedModelsOnly) {
        this.installedModelsOnly = installedModelsOnly;
        this.account = account;
        owner = UserConfig.getInstance(account).getClientUserId();
        this.text = text;
        this.source = supported(source);
        this.target = supported(target);
        this.callback = callback;
        cacheKey = text != null && text.length() <= 32768
                           ? RovegramTranslationCache.key(account, owner, this.source, this.target, text)
                           : null;
    }

    /** Explicit device-wide choice, or the two/four-worker automatic policy. */
    public static int maxConcurrency() {
        int selected = RovegramTranslationSettings.concurrency();
        if (selected != 0)
            return selected;
        if (parallelLimit == 0) {
            try {
                ActivityManager manager = (ActivityManager)ApplicationLoader.applicationContext.getSystemService(
                        Context.ACTIVITY_SERVICE);
                parallelLimit = manager == null || manager.isLowRamDevice() ||
                                                Runtime.getRuntime().maxMemory() < 192L * 1024 * 1024
                                        ? 2
                                        : 4;
            } catch (RuntimeException e) {
                parallelLimit = 2;
            }
        }
        return parallelLimit;
    }

    /** UI-thread settings event. In-flight SDK work finishes without oversubscribing the new limit. */
    public static void onConcurrencyChanged() {
        AndroidUtilities.runOnUIThread(() -> {
            int limit = maxConcurrency();
            for (Slot slot : slots) {
                if (slot.index >= limit && slot.request == null)
                    closeWarm(slot);
            }
            drain();
        });
    }

    public static RovegramLocalTranslator start(int account, String text, String source, String target,
                                              Callback callback) {
        RovegramLocalTranslator request = new RovegramLocalTranslator(account, text, source, target, callback, false);
        AndroidUtilities.runOnUIThread(request::enqueue);
        return request;
    }

    /** Background feeds must not start downloads, even after general model consent. */
    public static RovegramLocalTranslator startWithInstalledModels(
            int account, String text, String source, String target, Callback callback) {
        RovegramLocalTranslator request = new RovegramLocalTranslator(account, text, source, target, callback, true);
        AndroidUtilities.runOnUIThread(request::enqueue);
        return request;
    }

    private void enqueue() {
        if (!active())
            return;
        if (text == null || text.isEmpty() || text.length() > 32768 || target == null) {
            finish(null, true);
            return;
        }
        if (!RovegramTranslationPolicy.hasLanguageText(text)) {
            finish(text, false);
            return;
        }
        String cached = cache.get(cacheKey);
        if (cached != null) {
            finish(cached, false);
            return;
        }
        if (waiting.size() >= MAX_WAITING) {
            finish(null, false);
            return;
        }
        waiting.addLast(this);
        AndroidUtilities.runOnUIThread(timeout, 120_000);
        drain();
    }

    private static Slot available(RovegramLocalTranslator request) {
        // Count every occupied slot, including uncancellable work above a newly reduced limit.
        int occupied = 0;
        for (Slot slot : slots)
            if (slot.request != null)
                occupied++;
        if (occupied >= maxConcurrency())
            return null;
        Slot first = null;
        String pair = request.source == null ? null : request.source + ":" + request.target;
        for (int i = 0; i < maxConcurrency(); i++) {
            Slot slot = slots[i];
            if (slot.request != null)
                continue;
            if (pair != null && pair.equals(slot.pair))
                return slot;
            if (first == null)
                first = slot;
        }
        return first;
    }

    private static void drain() {
        if (draining)
            return;
        draining = true;
        try {
            while (!waiting.isEmpty() && preparing == null && bootstrap == null && !managingModels &&
                   !modelDownloadPending) {
                RovegramLocalTranslator next = waiting.peekFirst();
                Slot slot = available(next);
                if (slot == null)
                    return;
                waiting.removeFirst();
                slot.request = next;
                next.slot = slot;
                preparing = next;
                AndroidUtilities.cancelRunOnUIThread(slot.idleRelease);
                try {
                    if (next.active())
                        next.identify();
                } catch (RuntimeException e) {
                    next.nativePending = false;
                    next.finish(null, false);
                }
            }
        } finally {
            draining = false;
        }
    }

    private boolean active() {
        if (done)
            return false;
        if (owner != UserConfig.getInstance(account).getClientUserId()) {
            finish(null, false);
            return false;
        }
        return true;
    }

    private static String supported(String tag) {
        String normalized = RovegramTranslationPolicy.languageTag(tag);
        return normalized == null ? null : TranslateLanguage.fromLanguageTag(normalized);
    }

    private void identify() {
        if (source != null) {
            prepare(source);
            return;
        }
        callback.stage(Stage.IDENTIFYING);
        if (!active())
            return;
        identifier = LanguageIdentification.getClient();
        nativePending = true;
        identifier.identifyLanguage(text)
                .addOnSuccessListener(tag -> {
                    nativePending = false;
                    if (!active()) {
                        release(false);
                        return;
                    }
                    identifier.close();
                    identifier = null;
                    String detected = supported(tag);
                    if (detected == null)
                        finish(null, true);
                    else
                        prepare(detected);
                })
                .addOnFailureListener(e -> failure());
    }

    private void prepare(String detected) {
        if (!active())
            return;
        if (detected.equals(target)) {
            finish(text, false);
            return;
        }
        String pair = detected + ":" + target;
        if (!pair.equals(slot.pair)) {
            closeWarm(slot);
            // Different executors avoid sharing one serial ML Kit task queue between workers.
            slot.executor = Executors.newSingleThreadExecutor(
                    runnable -> new Thread(runnable, "RovegramTranslate-" + slot.index));
            slot.warm = Translation.getClient(new TranslatorOptions.Builder()
                                                      .setSourceLanguage(detected)
                                                      .setTargetLanguage(target)
                                                      .setExecutor(slot.executor)
                                                      .build());
            slot.pair = pair;
        }
        callback.stage(Stage.PREPARING);
        if (!active())
            return;
        if (slot.prepared) {
            translate();
            return;
        }
        nativePending = true;
        RemoteModelManager.getInstance()
                .getDownloadedModels(TranslateRemoteModel.class)
                .addOnSuccessListener(models -> {
                    nativePending = false;
                    if (!active()) {
                        release(false);
                        return;
                    }
                    boolean missing = !has(models, detected) || !has(models, target);
                    if (installedModelsOnly) {
                        if (missing) {
                            finish(null, false);
                        } else {
                            slot.prepared = true;
                            translate();
                        }
                        return;
                    }
                    if (missing && !RovegramTranslationSettings.modelConsent(account)) {
                        callback.stage(Stage.NEEDS_MODELS);
                        cancel();
                        return;
                    }
                    if (!fitsModels(models, detected, target)) {
                        finish(null, false);
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastModelLimitNotice >= 30_000) {
                            lastModelLimitNotice = now;
                            NotificationCenter.getGlobalInstance().postNotificationName(
                                    NotificationCenter.showBulletin, org.telegram.ui.Components.Bulletin.TYPE_ERROR,
                                    LocaleController.getString(R.string.RovegramTranslationModelLimit));
                        }
                        return;
                    }
                    DownloadConditions.Builder conditions = new DownloadConditions.Builder();
                    nativePending = true;
                    modelDownloadPending = true;
                    if (missing)
                        notifyFirstModelDownload();
                    slot.warm.downloadModelIfNeeded(conditions.build())
                            .addOnSuccessListener(v -> {
                                modelDownloadPending = false;
                                nativePending = false;
                                if (!active()) {
                                    release(false);
                                    return;
                                }
                                slot.prepared = true;
                                translate();
                            })
                            .addOnFailureListener(e -> {
                                modelDownloadPending = false;
                                failure();
                            });
                })
                .addOnFailureListener(e -> failure());
    }

    /** One device-wide notice, only after a missing model has passed download checks. */
    public static boolean notifyFirstModelDownload() {
        android.content.SharedPreferences preferences = MessagesController.getGlobalMainSettings();
        if (preferences.getBoolean("rove_first_model_download_notice_shown", false))
            return false;
        preferences.edit().putBoolean("rove_first_model_download_notice_shown", true).apply();
        android.widget.Toast
                .makeText(ApplicationLoader.applicationContext,
                          LocaleController.getString(R.string.RovegramTranslationFirstDownload),
                          android.widget.Toast.LENGTH_SHORT)
                .show();
        return true;
    }

    public static boolean fitsModels(Set<TranslateRemoteModel> models, String source, String target) {
        int missing = 0;
        if (!has(models, source))
            missing++;
        if (!target.equals(source) && !has(models, target))
            missing++;
        return RovegramTranslationModelPolicy.allows(models.size(), missing, RovegramTranslationSettings.modelLimit());
    }

    public static boolean canAddModel(Set<TranslateRemoteModel> models, String language) {
        for (TranslateRemoteModel model : models)
            if (language.equals(model.getLanguage()))
                return true;
        return RovegramTranslationModelPolicy.allows(models.size(), 1, RovegramTranslationSettings.modelLimit());
    }

    private static boolean has(Set<TranslateRemoteModel> models, String language) {
        if (TranslateLanguage.ENGLISH.equals(language))
            return true;
        for (TranslateRemoteModel model : models)
            if (language.equals(model.getLanguage()))
                return true;
        return false;
    }

    private void translate() {
        // ML Kit's first native initialization must finish before a second cold client starts.
        if (!nativeReady)
            bootstrap = this;
        endPreparation();
        AndroidUtilities.cancelRunOnUIThread(timeout);
        AndroidUtilities.runOnUIThread(timeout, 30_000);
        callback.stage(Stage.TRANSLATING);
        if (!active())
            return;
        nativePending = true;
        slot.warm.translate(text)
                .addOnSuccessListener(result -> {
                    nativePending = false;
                    nativeReady = true;
                    if (bootstrap == this)
                        bootstrap = null;
                    if (!active()) {
                        release(false);
                        return;
                    }
                    if (generation == cacheGeneration)
                        cache.put(cacheKey, result);
                    AndroidUtilities.cancelRunOnUIThread(expireCache);
                    AndroidUtilities.runOnUIThread(expireCache, RovegramTranslationCache.TTL_MS);
                    finish(result, false);
                })
                .addOnFailureListener(e -> failure());
        AndroidUtilities.runOnUIThread(RovegramLocalTranslator::drain);
    }

    private void endPreparation() {
        if (preparing == this)
            preparing = null;
    }

    private void failure() {
        nativePending = false;
        if (bootstrap == this)
            bootstrap = null;
        if (!active()) {
            release(false);
            return;
        }
        finish(null, false);
    }

    private void finish(String result, boolean unsupported) {
        if (done)
            return;
        Callback listener = callback;
        done = true;
        callback = null;
        text = null;
        cacheKey = null;
        endPreparation();
        if (!nativePending)
            release(result != null);
        else if (slot != null)
            slot.discard = true;
        AndroidUtilities.runOnUIThread(RovegramLocalTranslator::drain);
        if (result != null)
            listener.success(result);
        else
            listener.error(unsupported);
    }

    private void release(boolean reuse) {
        if (released)
            return;
        released = true;
        if (bootstrap == this)
            bootstrap = null;
        waiting.remove(this);
        text = null;
        cacheKey = null;
        AndroidUtilities.cancelRunOnUIThread(timeout);
        if (identifier != null) {
            identifier.close();
            identifier = null;
        }
        endPreparation();
        if (slot != null && slot.request == this) {
            if (!reuse || slot.discard || slot.index >= maxConcurrency())
                closeWarm(slot);
            slot.discard = false;
            slot.request = null;
            if (slot.warm != null)
                AndroidUtilities.runOnUIThread(slot.idleRelease, 60_000);
        }
        AndroidUtilities.runOnUIThread(RovegramLocalTranslator::drain);
    }

    public void cancel() {
        if (done)
            return;
        done = true;
        callback = null;
        text = null;
        cacheKey = null;
        endPreparation();
        if (!nativePending)
            release(false);
        else if (slot != null)
            slot.discard = true;
        AndroidUtilities.runOnUIThread(RovegramLocalTranslator::drain);
    }

    private static void closeWarm(Slot slot) {
        AndroidUtilities.cancelRunOnUIThread(slot.idleRelease);
        if (slot.warm != null)
            slot.warm.close();
        if (slot.executor != null)
            slot.executor.shutdown();
        slot.warm = null;
        slot.executor = null;
        slot.pair = null;
        slot.prepared = false;
    }

    /** Clears bounded caches without interrupting SDK work or removing installed models. */
    public static void clearMemory() {
        if (presentationCleanup != null)
            presentationCleanup.run();
        cache.clear();
        RovegramLocalReplyCache.clear();
        cacheGeneration++;
        AndroidUtilities.cancelRunOnUIThread(expireCache);
        for (Slot slot : slots) {
            if (slot.request == null)
                closeWarm(slot);
            else
                slot.discard = true;
        }
    }

    public static int cacheBytes() {
        return cache.bytes();
    }

    public static void clearAccount(int account) {
        cache.clearAccount(account);
        RovegramLocalReplyCache.clearAccount(account);
        for (RovegramLocalTranslator request : new java.util.ArrayList<>(waiting))
            if (request.account == account)
                request.cancel();
        for (Slot slot : slots)
            if (slot.request != null && slot.request.account == account)
                slot.request.cancel();
    }

    public static boolean beginModelManagement() {
        if (managingModels || modelDownloadPending)
            return false;
        for (Slot slot : slots)
            if (slot.request != null)
                return false;
        managingModels = true;
        clearMemory();
        return true;
    }

    public static void endModelManagement() {
        managingModels = false;
        AndroidUtilities.runOnUIThread(RovegramLocalTranslator::drain);
    }
}
