package org.telegram.messenger;

import android.os.SystemClock;
import android.text.TextUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.TranslateAlert2;

/** UI-thread owner of official text batches and per-item local fallback. Never changes chat engine mode. */
public final class RovegramChatTranslationRequests {
    private static final long OFFICIAL_TIMEOUT = 45_000, LOCAL_TIMEOUT = 120_000, ERROR_INTERVAL = 30_000;
    private static final int MAX_ITEMS = 64, MAX_BYTES = 4 * 1024 * 1024;
    private final int account;
    private final TranslateController controller;
    private final RovegramChatTranslationQueue local;
    private final LinkedHashMap<String, Item> items = new LinkedHashMap<>();
    private int bytes;
    private long cancellationVersion;
    private long lastError = -ERROR_INTERVAL;

    private static final class Batch {
        final ArrayList<Item> items = new ArrayList<>();
        long owner, dialog;
        String target;
        int request;
        boolean settled;
        Runnable timeout;
    }

    private static final class Item {
        Batch batch;
        int id, bytes;
        String key;
        boolean transcription, local;
        TLRPC.TL_textWithEntities source;
        Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String> callback;
        Runnable timeout;
    }

    public RovegramChatTranslationRequests(int account, TranslateController controller) {
        this.account = account;
        this.controller = controller;
        // One bounded official batch must fit without evicting its own fallback items.
        local = new RovegramChatTranslationQueue(account, MAX_ITEMS);
    }

    public boolean contains(long dialog, int id) {
        return items.containsKey(dialog + ":" + id);
    }

    public void
    translate(long dialog, ArrayList<Integer> ids, ArrayList<TLRPC.TL_textWithEntities> sources, String target,
              boolean transcription,
              ArrayList<Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String>> callbacks) {
        long version = cancellationVersion;
        Batch batch = new Batch();
        batch.owner = UserConfig.getInstance(account).getClientUserId();
        batch.dialog = dialog;
        batch.target = target;
        if (!valid(batch))
            return;
        TLRPC.TL_messages_translateText request = new TLRPC.TL_messages_translateText();
        request.flags |= transcription ? 2 : 1;
        if (!transcription)
            request.peer = MessagesController.getInstance(account).getInputPeer(dialog);
        request.to_lang = TranslateController.normalizeLanguage(target);
        for (int i = 0; i < ids.size(); i++) {
            if (!canSend(batch, version)) {
                discard(batch);
                return;
            }
            String key = dialog + ":" + ids.get(i);
            if (items.containsKey(key))
                continue;
            int weight = 512 + (sources.get(i).text == null ? 0 : sources.get(i).text.length() * 2);
            if (items.size() >= MAX_ITEMS || bytes + weight > MAX_BYTES) {
                callbacks.get(i).run(transcription, ids.get(i), null, target);
                continue;
            }
            Item item = new Item();
            item.batch = batch;
            item.id = ids.get(i);
            item.key = key;
            item.bytes = weight;
            item.transcription = transcription;
            item.source = sources.get(i);
            item.callback = callbacks.get(i);
            batch.items.add(item);
            items.put(key, item);
            bytes += weight;
        }
        // Capacity callbacks are synchronous and may cancel work or replace the account.
        // Rebuild the wire order only from live items; response positions use this same list.
        if (!canSend(batch, version)) {
            discard(batch);
            return;
        }
        batch.items.removeIf(item -> items.get(item.key) != item);
        if (batch.items.isEmpty())
            return;
        for (Item item : batch.items) {
            request.id.add(item.id);
            request.text.add(item.source);
        }
        batch.timeout = () -> {
            if (batch.settled)
                return;
            if (batch.request != 0)
                ConnectionsManager.getInstance(account).cancelRequest(batch.request, true);
            settle(batch, null, false);
        };
        AndroidUtilities.runOnUIThread(batch.timeout, OFFICIAL_TIMEOUT);
        batch.request = ConnectionsManager.getInstance(account).sendRequest(
                request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                    if (batch.settled)
                        return;
                    settle(batch,
                           response instanceof TLRPC.TL_messages_translateResult
                                   ? ((TLRPC.TL_messages_translateResult)response).result
                                   : null,
                           error != null && "QUOTA_EXCEEDED".equals(error.text));
                }));
    }

    private boolean canSend(Batch batch, long version) {
        return !batch.settled && version == cancellationVersion && valid(batch);
    }

    private void discard(Batch batch) {
        for (Item item : batch.items)
            remove(item);
    }

    private boolean valid(Batch batch) {
        return batch.owner == UserConfig.getInstance(account).getClientUserId() &&
                controller.isTranslatingDialog(batch.dialog) && !controller.useLocalChatTranslation() &&
                TextUtils.equals(batch.target, controller.getDialogTranslateTo(batch.dialog));
    }

    private boolean active(Item item) {
        return items.get(item.key) == item && valid(item.batch);
    }

    private boolean canFallback() {
        return RovegramTranslationPolicy.canFallback(RovegramTranslationSettings.mode(account),
                                                   RovegramTranslationSettings.fallback(account));
    }

    private void settle(Batch batch, ArrayList<TLRPC.TL_textWithEntities> results, boolean quota) {
        batch.settled = true; // Late official callbacks cannot overtake a local attempt.
        batch.request = 0;
        AndroidUtilities.cancelRunOnUIThread(batch.timeout);
        for (int i = 0; i < batch.items.size(); i++) {
            Item item = batch.items.get(i);
            if (!active(item)) {
                remove(item);
                continue;
            }
            TLRPC.TL_textWithEntities result = results != null && i < results.size() ? results.get(i) : null;
            if (result != null && !TextUtils.isEmpty(result.text)) {
                finish(item, TranslateAlert2.preprocess(item.source, result));
            } else if (canFallback()) {
                fallback(item);
            } else {
                finish(item, null);
                error(quota ? R.string.TranslationFailedAlert1 : R.string.TranslationFailedAlert2);
            }
        }
    }

    private void fallback(Item item) {
        item.local = true;
        item.timeout = () -> {
            if (!active(item)) {
                remove(item);
                return;
            }
            finish(item, null);
            error(R.string.RovegramTranslationError);
        };
        AndroidUtilities.runOnUIThread(item.timeout, LOCAL_TIMEOUT);
        local.enqueue(item.batch.dialog, item.id, item.source.text, "und", item.batch.target,
                      new RovegramChatTranslationQueue.Callback() {
                          @Override
                          public void success(String text) {
                              if (!active(item)) {
                                  remove(item);
                                  return;
                              }
                              if (!canFallback()) {
                                  finish(item, null);
                                  return;
                              }
                              TLRPC.TL_textWithEntities result = new RovegramLocalTranslationText();
                              result.text = text;
                              finish(item, result);
                          }

                          @Override
                          public void error(boolean needsModels, boolean unsupported) {
                              if (!active(item)) {
                                  remove(item);
                                  return;
                              }
                              finish(item, null); // Keep other successful translations and the chat setting.
                              RovegramChatTranslationRequests.this.error(needsModels ? R.string.RovegramTranslationConsent
                                                                       : unsupported
                                                                               ? R.string.RovegramTranslationUnsupported
                                                                               : R.string.RovegramTranslationError);
                          }
                      });
    }

    private void finish(Item item, TLRPC.TL_textWithEntities result) {
        if (!active(item)) {
            remove(item);
            return;
        }
        Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String> callback = item.callback;
        remove(item);
        callback.run(item.transcription, item.id, result, item.batch.target);
    }

    private void remove(Item item) {
        if (items.get(item.key) != item)
            return;
        items.remove(item.key);
        bytes -= item.bytes;
        item.source = null;
        item.callback = null;
        if (item.timeout != null)
            AndroidUtilities.cancelRunOnUIThread(item.timeout);
        if (item.local)
            local.cancel(item.batch.dialog, item.id);
        boolean empty = true;
        for (Item other : item.batch.items)
            if (items.get(other.key) == other)
                empty = false;
        if (empty && !item.batch.settled) {
            item.batch.settled = true;
            if (item.batch.timeout != null)
                AndroidUtilities.cancelRunOnUIThread(item.batch.timeout);
            if (item.batch.request != 0)
                ConnectionsManager.getInstance(account).cancelRequest(item.batch.request, true);
        }
    }

    private void error(int label) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastError < ERROR_INTERVAL)
            return;
        lastError = now;
        NotificationCenter.getGlobalInstance().postNotificationName(
                NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, LocaleController.getString(label));
    }

    public void cancel(long dialog) {
        cancellationVersion++;
        for (Item item : new ArrayList<>(items.values()))
            if (item.batch.dialog == dialog)
                remove(item);
    }

    public void cancel(long dialog, int id) {
        cancellationVersion++;
        Item item = items.get(dialog + ":" + id);
        if (item != null)
            remove(item);
    }

    public void cancelAll() {
        cancellationVersion++;
        for (Item item : new ArrayList<>(items.values()))
            remove(item);
    }
}
