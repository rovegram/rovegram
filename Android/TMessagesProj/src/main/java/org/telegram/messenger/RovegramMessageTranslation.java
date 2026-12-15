package org.telegram.messenger;

import android.text.TextUtils;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.Bulletin;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/** Account-owned, transient single-message presentation; never changes stored source text. */
public final class RovegramMessageTranslation {
    private static final int MAX_ENTRIES = 128, MAX_BYTES = 2 * 1024 * 1024, MAX_RUNNING = 8;
    private static final LinkedHashMap<Entry, RovegramMessageTranslation> retained = new LinkedHashMap<>();
    private final int account;
    private final TranslateController controller;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();
    private long lastConsentError = -30_000;

    private static final class Entry {
        String key, source, target;
        long owner, dialog;
        WeakReference<MessageObject> message;
        boolean loading, visible, local, needsModels;
        int request, attempt, messageId;
        RovegramLocalTranslator translator;
        Runnable timeout;
        TLRPC.TL_textWithEntities result;
    }

    public RovegramMessageTranslation(int account, TranslateController controller) {
        this.account = account;
        this.controller = controller;
        RovegramLocalTranslator.setPresentationCleanup(RovegramMessageTranslation::clearPresentation);
    }

    public static boolean supports(MessageObject message) {
        return message != null && message.messageOwner != null && !message.isRestrictedMessage &&
                !message.isSponsored() && !message.isEphemeral() && !message.isAnimatedEmoji() && !message.isDice() &&
                message.getId() > 0 && !DialogObject.isEncryptedDialog(message.getDialogId()) && !message.scheduled &&
                !message.preview && !message.isVoiceTranscriptionOpen() && !message.summarized &&
                !message.messageOwner.summarizedOpen && message.type == MessageObject.TYPE_TEXT &&
                !TextUtils.isEmpty(message.messageOwner.message);
    }

    public boolean useLocal() {
        return RovegramTranslationPolicy.useLocalForMessage(RovegramTranslationSettings.mode(account));
    }

    private String key(MessageObject message) {
        return message.getDialogId() + ":" + message.getId();
    }

    private Entry entry(MessageObject message) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper() || message == null ||
            message.messageOwner == null)
            return null;
        Entry entry = entries.get(key(message));
        if (!valid(entry, message))
            return null;
        entry.message = new WeakReference<>(message);
        return entry;
    }

    private boolean valid(Entry entry, MessageObject message) {
        return entry != null && entry.owner == UserConfig.getInstance(account).getClientUserId() &&
                TextUtils.equals(entry.source, message.messageOwner.message) &&
                TextUtils.equals(entry.target, controller.getDialogTranslateTo(entry.dialog));
    }

    private boolean current(Entry entry) {
        MessageObject message = entry.message.get();
        return entries.get(entry.key) == entry && message != null && valid(entry, message) &&
                !controller.blocksInlineChatTranslation(entry.dialog);
    }

    public boolean isShowing(MessageObject message) {
        return visibleResult(message) != null;
    }

    public boolean isLoading(MessageObject message) {
        Entry entry = entry(message);
        return entry != null && entry.loading;
    }

    public boolean needsConsent(MessageObject message) {
        Entry entry = entry(message);
        return useLocal() || entry != null && entry.needsModels &&
                                     RovegramTranslationPolicy.canFallback(RovegramTranslationSettings.mode(account),
                                                                         RovegramTranslationSettings.fallback(account));
    }

    public boolean isLocal(MessageObject message) {
        return visibleResult(message) instanceof RovegramLocalTranslationText;
    }

    public boolean canTranslateMessage(MessageObject message) {
        return supports(message) && message.currentAccount == account && controller.isContextTranslateEnabled() &&
                !controller.blocksInlineChatTranslation(message.getDialogId());
    }

    /** Presentation-only: never install a single-message result on the persistable TL owner. */
    TLRPC.TL_textWithEntities visibleResult(MessageObject message) {
        // A rebound row may have become restricted, ephemeral, a preview, or a different type/account.
        if (!supports(message) || message.currentAccount != account)
            return null;
        Entry entry = entry(message);
        if (entry == null || !entry.visible || controller.blocksInlineChatTranslation(entry.dialog)
                || message.messageOwner.summarizedOpen || message.messageOwner.voiceTranscriptionOpen)
            return null;
        return entry.result;
    }

    public void toggle(MessageObject message) {
        if (!canTranslateMessage(message))
            return;
        for (Entry old : new ArrayList<>(entries.values())) {
            MessageObject existing = old.message.get();
            if (existing == null || !valid(old, existing))
                remove(old.key);
        }
        Entry previous = entry(message);
        if (previous != null && previous.loading)
            return; // Repeated taps never create another job.
        if (previous != null && previous.result != null) {
            previous.visible = !previous.visible;
            changed(previous);
            return;
        }
        int running = 0;
        for (Entry entry : entries.values())
            if (entry.loading)
                running++;
        if (running >= MAX_RUNNING) {
            error(R.string.RovegramTranslationWorking);
            return;
        }
        boolean retryLocal = previous != null && previous.needsModels &&
                             RovegramTranslationPolicy.canFallback(RovegramTranslationSettings.mode(account),
                                                                 RovegramTranslationSettings.fallback(account));
        remove(key(message));
        Entry entry = new Entry();
        entry.key = key(message);
        entry.dialog = message.getDialogId();
        entry.messageId = message.getId();
        entry.owner = UserConfig.getInstance(account).getClientUserId();
        entry.source = message.messageOwner.message;
        entry.target = controller.getDialogTranslateTo(entry.dialog);
        entry.message = new WeakReference<>(message);
        entry.loading = true;
        entries.put(entry.key, entry);
        retained.put(entry, this);
        trim();
        if (!current(entry))
            return;
        entry.timeout = () -> expireRequest(entry);
        AndroidUtilities.runOnUIThread(entry.timeout, 120_000);
        changed(entry);
        if (useLocal() || retryLocal)
            local(entry);
        else
            cloud(entry);
    }

    private void local(Entry entry) {
        if (!current(entry))
            return;
        entry.local = true;
        final int attempt = ++entry.attempt;
        RovegramLocalTranslator request = RovegramLocalTranslator.start(
                account, entry.source, "und", entry.target, new RovegramLocalTranslator.Callback() {
                    @Override
                    public void stage(RovegramLocalTranslator.Stage stage) {
                        if (entry.attempt == attempt && stage == RovegramLocalTranslator.Stage.NEEDS_MODELS)
                            fail(entry, true, R.string.RovegramTranslationConsent);
                    }
                    @Override
                    public void success(String text) {
                        if (entry.attempt != attempt)
                            return;
                        TLRPC.TL_textWithEntities result = new RovegramLocalTranslationText();
                        result.text = text;
                        complete(entry, result);
                    }
                    @Override
                    public void error(boolean unsupported) {
                        if (entry.attempt != attempt)
                            return;
                        fail(entry, false,
                             unsupported ? R.string.RovegramTranslationUnsupported : R.string.RovegramTranslationError);
                    }
                });
        if (current(entry) && entry.loading && entry.attempt == attempt)
            entry.translator = request;
        else
            request.cancel();
    }

    private void cloud(Entry entry) {
        final int attempt = ++entry.attempt;
        TLRPC.TL_messages_translateText request = new TLRPC.TL_messages_translateText();
        request.flags |= 1;
        request.peer = MessagesController.getInstance(account).getInputPeer(entry.dialog);
        request.id.add(entry.message.get().getId());
        request.to_lang = entry.target;
        entry.request = ConnectionsManager.getInstance(account).sendRequest(
                request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                    if (!current(entry) || !entry.loading || entry.attempt != attempt)
                        return;
                    entry.request = 0;
                    if (response instanceof TLRPC.TL_messages_translateResult &&
                        !((TLRPC.TL_messages_translateResult)response).result.isEmpty() &&
                        ((TLRPC.TL_messages_translateResult)response).result.get(0) != null &&
                        !TextUtils.isEmpty(((TLRPC.TL_messages_translateResult)response).result.get(0).text)) {
                        complete(entry, ((TLRPC.TL_messages_translateResult)response).result.get(0));
                    } else if (RovegramTranslationPolicy.canFallback(RovegramTranslationSettings.mode(account),
                                                                   RovegramTranslationSettings.fallback(account))) {
                        fallback(entry);
                    } else
                        fail(entry, false, R.string.RovegramTranslationError);
                }));
        AndroidUtilities.cancelRunOnUIThread(entry.timeout);
        entry.timeout = () -> {
            if (!current(entry) || !entry.loading) {
                if (entries.get(entry.key) == entry)
                    remove(entry.key);
                return;
            }
            if (entry.attempt != attempt)
                return;
            if (entry.request != 0)
                ConnectionsManager.getInstance(account).cancelRequest(entry.request, true);
            entry.request = 0;
            if (RovegramTranslationPolicy.canFallback(RovegramTranslationSettings.mode(account),
                                                    RovegramTranslationSettings.fallback(account))) {
                fallback(entry);
            } else
                fail(entry, false, R.string.RovegramTranslationError);
        };
        AndroidUtilities.runOnUIThread(entry.timeout, 45_000);
    }

    private void fallback(Entry entry) {
        AndroidUtilities.cancelRunOnUIThread(entry.timeout);
        entry.timeout = () -> expireRequest(entry);
        AndroidUtilities.runOnUIThread(entry.timeout, 120_000);
        local(entry); // The shared adapter still enforces model consent and download policy.
    }

    private void complete(Entry entry, TLRPC.TL_textWithEntities result) {
        if (!current(entry) || !entry.loading)
            return;
        if (result == null || TextUtils.isEmpty(result.text) || result.text.length() > 32768) {
            fail(entry, false, R.string.RovegramTranslationError);
            return;
        }
        stop(entry);
        entry.result = result;
        entry.visible = true;
        expirePresentation(entry);
        trim();
        if (current(entry))
            changed(entry);
    }

    private void fail(Entry entry, boolean needsModels, int label) {
        if (!current(entry) || !entry.loading)
            return;
        stop(entry);
        entry.needsModels = needsModels;
        expirePresentation(entry);
        changed(entry);
        error(label);
    }

    private void expireRequest(Entry entry) {
        if (current(entry))
            fail(entry, false, R.string.RovegramTranslationError);
        else if (entries.get(entry.key) == entry)
            remove(entry.key);
    }

    private void expirePresentation(Entry entry) {
        entry.timeout = () -> {
            if (entries.get(entry.key) == entry)
                remove(entry.key);
        };
        AndroidUtilities.runOnUIThread(entry.timeout, RovegramTranslationCache.TTL_MS);
    }

    private void error(int label) {
        if (label == R.string.RovegramTranslationConsent) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastConsentError < 30_000)
                return;
            lastConsentError = now;
        }
        NotificationCenter.getGlobalInstance().postNotificationName(
                NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, LocaleController.getString(label));
    }

    private void changed(Entry entry) {
        // Re-evaluate current presentation on delivery; no persistable owner is ever propagated.
        NotificationCenter.getInstance(account).postNotificationName(
                NotificationCenter.rovegramInlineTranslationChanged, entry.dialog, entry.messageId);
    }

    private void stop(Entry entry) {
        entry.loading = false;
        entry.attempt++;
        if (entry.timeout != null)
            AndroidUtilities.cancelRunOnUIThread(entry.timeout);
        entry.timeout = null;
        if (entry.translator != null)
            entry.translator.cancel();
        entry.translator = null;
        if (entry.request != 0)
            ConnectionsManager.getInstance(account).cancelRequest(entry.request, true);
        entry.request = 0;
    }

    private static int weight(Entry entry) {
        return 256 + entry.source.length() * 2 +
                (entry.result == null ? 0 : entry.result.text.length() * 2 + entry.result.entities.size() * 64);
    }

    private void trim() {
        int bytes = 0;
        for (Entry entry : retained.keySet())
            bytes += weight(entry);
        // These are process limits across every account, not a fresh allowance per login.
        while (retained.size() > MAX_ENTRIES || bytes > MAX_BYTES) {
            Entry oldest = retained.keySet().iterator().next();
            bytes -= weight(oldest);
            retained.get(oldest).remove(oldest.key);
        }
    }

    private void remove(String key) {
        Entry entry = entries.remove(key);
        if (entry == null)
            return;
        retained.remove(entry);
        boolean refresh = entry.visible || entry.loading;
        stop(entry);
        entry.visible = false;
        if (refresh)
            changed(entry); // Also repaint matching mirrors when the last weak wrapper is gone.
    }

    public void cancel(long dialog) {
        for (Entry entry : new ArrayList<>(entries.values()))
            if (entry.dialog == dialog)
                remove(entry.key);
    }

    public void invalidate(MessageObject message) {
        if (message != null)
            remove(key(message));
    }

    public void clear() {
        for (String key : new ArrayList<>(entries.keySet()))
            remove(key);
    }

    private static void clearPresentation() {
        while (!retained.isEmpty()) {
            Entry entry = retained.keySet().iterator().next();
            retained.get(entry).remove(entry.key);
        }
    }
}
