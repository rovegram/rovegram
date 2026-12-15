package org.telegram.messenger;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.res.Resources;
import android.icu.text.Collator;
import android.text.TextUtils;
import android.util.LongSparseArray;
import android.util.Pair;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;

import androidx.annotation.Nullable;

//import com.google.mlkit.common.model.RemoteModelManager;
//import com.google.mlkit.common.sdkinternal.MlKitContext;
//import com.google.mlkit.common.sdkinternal.SharedPrefManager;
//import com.google.mlkit.nl.translate.TranslateLanguage;
//import com.google.mlkit.nl.translate.TranslateRemoteModel;
//import com.google.mlkit.nl.translate.Translation;
//import com.google.mlkit.nl.translate.Translator;
//import com.google.mlkit.nl.translate.TranslatorOptions;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.InputSerializedData;
import org.telegram.tgnet.OutputSerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_iv;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.TranslateAlert2;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.PremiumPreviewFragment;
import org.telegram.ui.RestrictedLanguagesSelectActivity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public class TranslateController extends BaseController {

    public static final String UNKNOWN_LANGUAGE = "und";

    private static final int REQUIRED_TOTAL_MESSAGES_CHECKED = 6;
    private static final int REQUIRED_TOTAL_MESSAGES_CHECKED_AUTOTRANSLATE = 2;
    private static final float REQUIRED_PERCENTAGE_MESSAGES_TRANSLATABLE = .60F;
    private static final float REQUIRED_MIN_MESSAGES_TRANSLATABLE_AUTOTRANSLATE = 2;
    private static final float REQUIRED_MIN_PERCENTAGE_MESSAGES_UNKNOWN = .65F;
    private static final float REQUIRED_MIN_PERCENTAGE_MESSAGES_UNKNOWN_AUTOTRANSLATE = .80F;

    private static final int MAX_SYMBOLS_PER_REQUEST = 25000;
    private static final int MAX_MESSAGES_PER_REQUEST = 20;
    private static final int GROUPING_TRANSLATIONS_TIMEOUT = 80;

    private final LongSparseArray<Boolean> translatingDialogs = new LongSparseArray<>();
    private final Set<Long> translatableDialogs = new HashSet<>();
    private final HashMap<Long, TranslatableDecision> translatableDialogMessages = new HashMap<>();
    private final HashMap<Long, String> translateDialogLanguage = new HashMap<>();
    private final HashMap<Long, String> detectedDialogLanguage = new HashMap<>();
    private final HashMap<Long, HashMap<Integer, MessageObject>> keptReplyMessageObjects = new HashMap<>();
    private final Set<Long> hideTranslateDialogs = new HashSet<>();

    static class TranslatableDecision {
        Set<Integer> certainlyTranslatable = new HashSet<>();
        Set<Integer> unknown = new HashSet<>();
        Set<Integer> certainlyNotTranslatable = new HashSet<>();
    }

    private MessagesController messagesController;

    public TranslateController(MessagesController messagesController) {
        super(messagesController.currentAccount);
        this.messagesController = messagesController;

        AndroidUtilities.runOnUIThread(this::loadTranslatingDialogsCached, 150);
    }

    private RovegramMessageTranslation inlineTranslations;
    public synchronized RovegramMessageTranslation inlineTranslations() {
        if (inlineTranslations == null) inlineTranslations = new RovegramMessageTranslation(currentAccount, this);
        return inlineTranslations;
    }

    private RovegramChatTranslationQueue localChatQueue;

    private RovegramChatTranslationQueue localChatQueue() {
        if (localChatQueue == null) localChatQueue = new RovegramChatTranslationQueue(currentAccount);
        return localChatQueue;
    }

    public boolean useLocalChatTranslation() {
        return RovegramTranslationPolicy.useLocalForChat(RovegramTranslationSettings.mode(currentAccount), getUserConfig().isPremium());
    }

    private RovegramChatTranslationRequests officialTextRequests;

    private RovegramChatTranslationRequests officialTextRequests() {
        if (officialTextRequests == null) officialTextRequests = new RovegramChatTranslationRequests(currentAccount, this);
        return officialTextRequests;
    }

    private Object chatEngineEpoch = new Object();
    private final HashMap<Long, Object> chatDialogEpochs = new HashMap<>();
    private final HashMap<Long, ChatTargetRestart> deferredChatRestarts = new HashMap<>();

    private synchronized Object chatDialogEpoch(long dialogId) {
        Object epoch = chatDialogEpochs.get(dialogId);
        if (epoch == null) {
            epoch = new Object();
            chatDialogEpochs.put(dialogId, epoch);
        }
        return epoch;
    }

    private synchronized boolean chatEpochsCurrent(long dialogId, Object engineEpoch, Object dialogEpoch) {
        return engineEpoch == chatEngineEpoch && dialogEpoch != null && dialogEpoch == chatDialogEpochs.get(dialogId);
    }

    private synchronized boolean hasDeferredChatRestart(long dialogId) {
        return deferredChatRestarts.containsKey(dialogId);
    }

    private boolean wantsChatTranslation(long dialogId) {
        return translatingDialogs.get(dialogId, isChatAutoTranslated(dialogId)) || hasDeferredChatRestart(dialogId);
    }

    boolean blocksInlineChatTranslation(long dialogId) {
        return isTranslatingDialog(dialogId) || hasDeferredChatRestart(dialogId);
    }

    private synchronized void invalidateChatDialogEpoch(long dialogId) {
        chatDialogEpochs.remove(dialogId);
        ChatTargetRestart restart = deferredChatRestarts.remove(dialogId);
        if (restart != null) AndroidUtilities.cancelRunOnUIThread(restart);
    }

    private synchronized void clearChatDialogEpochs(boolean keepRestartIntent) {
        boolean save = false;
        for (ChatTargetRestart restart : deferredChatRestarts.values()) {
            AndroidUtilities.cancelRunOnUIThread(restart);
            if (keepRestartIntent && restart.isStillRequested()) {
                translatingDialogs.put(restart.dialogId, true);
                save = true;
            }
        }
        deferredChatRestarts.clear();
        chatDialogEpochs.clear();
        if (save) saveTranslatingDialogsCache();
    }

    private final class ChatTargetRestart implements Runnable {
        final long dialogId;
        final long owner = getUserConfig().getClientUserId();
        final Object engineEpoch = chatEngineEpoch;
        final Object dialogEpoch;
        final String language;

        ChatTargetRestart(long dialogId, String language) {
            this.dialogId = dialogId;
            this.dialogEpoch = chatDialogEpoch(dialogId);
            this.language = language;
        }

        boolean isStillRequested() {
            return owner == getUserConfig().getClientUserId() && chatEpochsCurrent(dialogId, engineEpoch, dialogEpoch)
                    && !isTranslateDialogHidden(dialogId)
                    && TextUtils.equals(language, getDialogTranslateTo(dialogId));
        }

        @Override public void run() {
            synchronized (TranslateController.this) {
                if (deferredChatRestarts.get(dialogId) != this) return;
                deferredChatRestarts.remove(dialogId);
                if (!isStillRequested()) return;
                translatingDialogs.put(dialogId, true);
                saveTranslatingDialogsCache();
            }
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, dialogId, isTranslatingDialog(dialogId));
        }
    }
    // AUTO may retain the local result of this official attempt, but never across an engine switch.
    private final java.util.WeakHashMap<RovegramLocalTranslationText, Boolean> currentChatFallbacks = new java.util.WeakHashMap<>();

    boolean isChatTranslationProviderCurrent(TLRPC.TL_textWithEntities text) {
        if (text == null) return !useLocalChatTranslation(); // Poll or article path.
        if (useLocalChatTranslation()) return text instanceof RovegramLocalTranslationText;
        return !(text instanceof RovegramLocalTranslationText) ||
                (RovegramTranslationPolicy.canFallback(RovegramTranslationSettings.mode(currentAccount),
                        RovegramTranslationSettings.fallback(currentAccount)) && currentChatFallbacks.containsKey(text));
    }

    private boolean hasCurrentChatTranslation(MessageObject message, String language) {
        if (!TextUtils.equals(language, message.messageOwner.translatedToLanguage)) return false;
        if (useLocalChatTranslation()) {
            return message.messageOwner.translatedText != null && isChatTranslationProviderCurrent(message.messageOwner.translatedText);
        }
        if (message.type == MessageObject.TYPE_ARTICLE) return message.messageOwner.translatedRichMessage != null;
        if (MessageObject.getMedia(message) instanceof TLRPC.TL_messageMediaPoll) {
            return message.messageOwner.translatedPoll != null && PollText.isFullyTranslated(message, message.messageOwner.translatedPoll);
        }
        TLRPC.TL_textWithEntities text = message.messageOwner.voiceTranscriptionOpen && message.messageOwner.voiceTranscriptionFinal
                ? message.messageOwner.translatedVoiceTranscription : message.messageOwner.translatedText;
        return text != null && isChatTranslationProviderCurrent(text);
    }

    private boolean matchesChatTextSource(MessageObject target, long dialogId, int id, boolean transcription,
                                          String expectedText, ArrayList<TLRPC.MessageEntity> expectedEntities) {
        if (target == null || target.messageOwner == null || target.getDialogId() != dialogId || target.getId() != id)
            return false;
        TLRPC.Message message = target.messageOwner;
        if (transcription) return message.voiceTranscriptionOpen && message.voiceTranscriptionFinal
                && TextUtils.equals(expectedText, message.voiceTranscription);
        return TextUtils.equals(expectedText, message.message)
                && (expectedEntities == message.entities ||
                    (expectedEntities == null || expectedEntities.isEmpty()) && (message.entities == null || message.entities.isEmpty()));
    }

    private boolean chatCallbackCurrent(Object epoch, Object dialogEpoch, long owner, long dialogId, String language, boolean local) {
        return chatEpochsCurrent(dialogId, epoch, dialogEpoch) && owner == getUserConfig().getClientUserId()
                && local == useLocalChatTranslation() && isTranslatingDialog(dialogId)
                && !isTranslateDialogHidden(dialogId) && TextUtils.equals(language, getDialogTranslateTo(dialogId));
    }

    public void onTranslationEngineChanged() {
        retireChatTranslations();
        notifyChatTranslationStates();
    }

    private void retireChatTranslations() {
        clearChatDialogEpochs(true); // Keep the latest enable intent, never the old timer or callback.
        chatEngineEpoch = new Object();
        currentChatFallbacks.clear();
        synchronized (newsTranslations) {
            newsTranslations.clear();
        }
        cancelAllTranslations();
    }

    private void notifyChatTranslationStates() {
        for (int i = 0; i < translatingDialogs.size(); i++) {
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, translatingDialogs.keyAt(i), isTranslatingDialog(translatingDialogs.keyAt(i)));
        }
    }

    public boolean isFeatureAvailable() {
        return isChatTranslateEnabled() && (useLocalChatTranslation() || UserConfig.getInstance(currentAccount).isPremium());
    }

    public boolean isFeatureAvailable(long dialogId) {
        if (!isChatTranslateEnabled()) {
            return false;
        }
        final TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
        return (
            useLocalChatTranslation() || UserConfig.getInstance(currentAccount).isPremium() ||
            chat != null && chat.autotranslation
        );
    }

    private Boolean chatTranslateEnabled;
    private Boolean contextTranslateEnabled;

    public boolean isChatTranslateEnabled() {
        if (!useLocalChatTranslation() && !getMessagesController().isTranslationsAutoEnabled()) {
            return false;
        }
        if (chatTranslateEnabled == null) {
            chatTranslateEnabled = messagesController.getMainSettings().getBoolean("translate_chat_button", true);
        }
        return chatTranslateEnabled;
    }

    public boolean isContextTranslateEnabled() {
        if (RovegramTranslationSettings.mode(currentAccount) != RovegramTranslationPolicy.OFFICIAL_ONLY) {
            return RovegramTranslationSettings.menuEnabled(currentAccount);
        }
        if (!getMessagesController().isTranslationsManualEnabled()) {
            return false;
        }
        if (contextTranslateEnabled == null) {
            contextTranslateEnabled = messagesController.getMainSettings().getBoolean("translate_button", MessagesController.getGlobalMainSettings().getBoolean("translate_button", false));
        }
        return contextTranslateEnabled;
    }

    public void setContextTranslateEnabled(boolean enable) {
        messagesController.getMainSettings().edit().putBoolean("translate_button", contextTranslateEnabled = enable).apply();
    }

    public void setChatTranslateEnabled(boolean enable) {
        final boolean previous = chatTranslateEnabled != null ? chatTranslateEnabled :
                messagesController.getMainSettings().getBoolean("translate_chat_button", true);
        messagesController.getMainSettings().edit().putBoolean("translate_chat_button", chatTranslateEnabled = enable).apply();
        if (previous != enable) {
            retireChatTranslations();
            notifyChatTranslationStates();
        }
    }

    public static boolean isSummarizable(MessageObject messageObject) {
        return (
            messageObject != null &&
            messageObject.messageOwner != null &&
            messageObject.messageOwner.summary_from_language != null &&
            !messageObject.isOutOwner() &&
            !messageObject.isRestrictedMessage &&
            !messageObject.isSponsored() &&
            (
                messageObject.type == MessageObject.TYPE_TEXT ||
                messageObject.type == MessageObject.TYPE_VIDEO ||
                messageObject.type == MessageObject.TYPE_PHOTO ||
//                messageObject.type == MessageObject.TYPE_VOICE ||
//                messageObject.type == MessageObject.TYPE_ROUND_VIDEO ||
                messageObject.type == MessageObject.TYPE_FILE ||
                messageObject.type == MessageObject.TYPE_MUSIC ||
                messageObject.type == MessageObject.TYPE_POLL
            ) && (
                !TextUtils.isEmpty(messageObject.messageOwner.message) &&
                messageObject.messageOwner.message.length() > 100
            )
        );
    }

    public static boolean isTranslatable(MessageObject messageObject) {
        return (
            messageObject != null &&
            messageObject.messageOwner != null &&
            !messageObject.isOutOwner() &&
            !messageObject.isRestrictedMessage &&
            !messageObject.isSponsored() &&
            !(MessageObject.getMedia(messageObject) instanceof TLRPC.TL_messageMediaWidget) &&
            (
                messageObject.type == MessageObject.TYPE_TEXT ||
                messageObject.type == MessageObject.TYPE_VIDEO ||
                messageObject.type == MessageObject.TYPE_PHOTO ||
                messageObject.type == MessageObject.TYPE_VOICE ||
                messageObject.type == MessageObject.TYPE_ROUND_VIDEO ||
                messageObject.type == MessageObject.TYPE_FILE ||
                messageObject.type == MessageObject.TYPE_MUSIC ||
                messageObject.type == MessageObject.TYPE_POLL ||
                messageObject.type == MessageObject.TYPE_ARTICLE
            ) && (
                !TextUtils.isEmpty(messageObject.messageOwner.message) ||
                MessageObject.getMedia(messageObject) instanceof TLRPC.TL_messageMediaPoll ||
                messageObject.messageOwner.rich_message != null ||
                (
                    messageObject.messageOwner.voiceTranscriptionOpen &&
                    !TextUtils.isEmpty(messageObject.messageOwner.voiceTranscription) &&
                    messageObject.messageOwner.voiceTranscriptionFinal
                )
            )
        );
    }

    public boolean isDialogTranslatable(long dialogId) {
        return (
            translatableDialogs.contains(dialogId) &&
            isFeatureAvailable(dialogId) &&
            !DialogObject.isEncryptedDialog(dialogId) &&
            getUserConfig().getClientUserId() != dialogId
            /* DialogObject.isChatDialog(dialogId) &&*/
        );
    }

    public boolean isTranslateDialogHidden(long dialogId) {
        if (hideTranslateDialogs.contains(dialogId)) {
            return true;
        }
        TLRPC.ChatFull chatFull = getMessagesController().getChatFull(-dialogId);
        if (chatFull != null) {
            return chatFull.translations_disabled;
        }
        TLRPC.UserFull userFull = getMessagesController().getUserFull(dialogId);
        if (userFull != null) {
            return userFull.translations_disabled;
        }
        return false;
    }

    private boolean isChatAutoTranslated(long dialogId) {
        if (!isDialogTranslatable(dialogId)) {
            return false;
        }
        final TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
        return chat != null && chat.autotranslation;
    }

    public boolean isTranslatingDialog(long dialogId) {
        return isFeatureAvailable(dialogId) && translatingDialogs.get(dialogId, isChatAutoTranslated(dialogId));
    }

    public void toggleTranslatingDialog(long dialogId) {
        toggleTranslatingDialog(dialogId, !wantsChatTranslation(dialogId));
    }

    public boolean toggleTranslatingDialog(long dialogId, boolean value) {
        boolean notified = false;
        final boolean restartPending = hasDeferredChatRestart(dialogId);
        final boolean wanted = wantsChatTranslation(dialogId);
        if (value && (!wanted || restartPending)) {
            invalidateChatDialogEpoch(dialogId);
            if (inlineTranslations != null) inlineTranslations.cancel(dialogId);
            translatingDialogs.put(dialogId, true);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, dialogId, true);
            notified = true;
        } else if (!value && wanted) {
            translatingDialogs.put((Long) dialogId, false);
            cancelTranslations(dialogId);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, dialogId, false);
            notified = true;
        }
        saveTranslatingDialogsCache();
        return notified;
    }

    // MARK: [NEWS-TRANSLATE] a post opened from News translated

    private static class NewsTranslation {
        int editDate;
        String from, to;
        TLRPC.TL_textWithEntities text;
    }

    /** News's translations of the posts opened from it, by dialog and message: their chat shows them without asking again */
    private final java.util.LinkedHashMap<String, NewsTranslation> newsTranslations = new java.util.LinkedHashMap<String, NewsTranslation>(16, .75f, true) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, NewsTranslation> eldest) {
            return size() > 100;
        }
    };

    /**
     * A post News shows translated (from → to) is opened, or previewed, in its chat: its translation is kept for the
     * chat's copies of the message, and a channel with no translation choice of its own (never turned on or off, never
     * hidden) is translated, as long as Translate Entire Chats is on (Premium) and the language isn't on Do Not Translate.
     */
    public void openedNewsTranslation(MessageObject post, String from, String to) {
        if (post == null || post.messageOwner == null || TextUtils.isEmpty(from) || TextUtils.isEmpty(to) || from.equals(to)) return;
        final TLRPC.Message m = post.messageOwner;
        if (m.translatedText == null || TextUtils.isEmpty(m.translatedText.text) || !to.equals(m.translatedToLanguage)) return;
        final long dialogId = post.getDialogId();
        final NewsTranslation t = new NewsTranslation();
        t.editDate = m.edit_date;
        t.from = from;
        t.to = to;
        t.text = m.translatedText;
        synchronized (newsTranslations) {
            newsTranslations.put(dialogId + "_" + m.id, t);
        }
        if (!getUserConfig().isPremium() || !isChatTranslateEnabled() || !isFeatureAvailable(dialogId)) return;
        if (translatingDialogs.indexOfKey(dialogId) >= 0 || isTranslateDialogHidden(dialogId) || isLanguageRestricted(from)) return;
        synchronized (this) {
            translatableDialogs.add(dialogId);
            detectedDialogLanguage.put(dialogId, from);
            // the chat goes on in the language News translated it into
            if (!to.equals(getDialogTranslateTo(dialogId))) translateDialogLanguage.put(dialogId, to);
            translatingDialogs.put(dialogId, true);
        }
        saveTranslatingDialogsCache();
        // the chat's list preview, if it is this post
        ArrayList<MessageObject> dialogMessages = messagesController.dialogMessage.get(dialogId);
        if (dialogMessages != null) {
            for (MessageObject dialogMessage : dialogMessages) {
                if (dialogMessage != null && applyNewsTranslation(dialogMessage.messageOwner) && dialogMessage.updateTranslation()) {
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, 0);
                }
            }
        }
        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, dialogId, true);
    }

    /**
     * A copy of a post opened from News translated (not edited since) takes News's translation when its chat is
     * translated into the same language, kept with the message; whether it took it. Any thread.
     */
    public boolean applyNewsTranslation(TLRPC.Message m) {
        if (m == null || m.id <= 0) return false;
        final NewsTranslation t;
        synchronized (newsTranslations) {
            if (newsTranslations.isEmpty()) return false;
            t = newsTranslations.get(MessageObject.getDialogId(m) + "_" + m.id);
        }
        if (t == null || t.editDate != m.edit_date) return false;
        if (m.translatedText != null && t.to.equals(m.translatedToLanguage)) return false;
        // only into the language the chat is translated into
        if (!t.to.equals(getDialogTranslateTo(MessageObject.getDialogId(m)))) return false;
        m.translatedText = t.text;
        m.translatedToLanguage = t.to;
        m.translatedPoll = null;
        if (m.originalLanguage == null) m.originalLanguage = t.from;
        getMessagesStorage().updateMessageCustomParams(MessageObject.getDialogId(m), m);
        return true;
    }

    private int hash(MessageObject messageObject) {
        if (messageObject == null) {
            return 0;
        }
        return Objects.hash(messageObject.getDialogId(), messageObject.getId());
    }

    public static String currentLanguage() {
        String lang = LocaleController.getInstance().getCurrentLocaleInfo().pluralLangCode;
        if (lang != null) {
            lang = lang.split("_")[0];
        }
        return lang;
    }

    public String getDialogTranslateTo(long dialogId) {
        String lang = translateDialogLanguage.get(dialogId);
        if (lang == null) {
            lang = TranslateAlert2.getToLanguage();
            if (lang == null || lang.equals(getDialogDetectedLanguage(dialogId))) {
                lang = currentLanguage();
            }
        }
        if ("nb".equals(lang)) {
            lang = "no";
        }
        return lang;
    }

    public void setDialogTranslateTo(long dialogId, String language) {
        final String target = "nb".equals(language) ? "no" : language;
        if (TextUtils.equals(getDialogTranslateTo(dialogId), target)) return;

        final boolean resume;
        synchronized (this) {
            final boolean wanted = wantsChatTranslation(dialogId);
            resume = wanted && isFeatureAvailable(dialogId) && !isTranslateDialogHidden(dialogId);
            // The chosen target is authoritative immediately; only the re-enable animation is delayed.
            translateDialogLanguage.put(dialogId, target);
            translatingDialogs.put(dialogId, wanted && !resume);
        }
        cancelTranslations(dialogId); // Cancels earlier restarts and retires their dispatch/completion generation.
        TranslateAlert2.setToLanguage(target);
        if (resume) {
            final ChatTargetRestart restart = new ChatTargetRestart(dialogId, getDialogTranslateTo(dialogId));
            synchronized (this) {
                deferredChatRestarts.put(dialogId, restart);
            }
            AndroidUtilities.runOnUIThread(restart, 150);
        }
        // Write the user's target and desired enable bit, not the temporary visual pause.
        saveTranslatingDialogsCache();
        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, dialogId, false);
    }

    public void updateDialogFull(long dialogId) {
        if (!isFeatureAvailable(dialogId) || !isDialogTranslatable(dialogId)) {
            return;
        }

        final boolean wasHidden = hideTranslateDialogs.contains(dialogId);

        boolean hidden = false;
        TLRPC.ChatFull chatFull = getMessagesController().getChatFull(-dialogId);
        if (chatFull != null) {
            hidden = chatFull.translations_disabled;
        } else {
            TLRPC.UserFull userFull = getMessagesController().getUserFull(dialogId);
            if (userFull != null) {
                hidden = userFull.translations_disabled;
            }
        }

        synchronized (this) {
            if (hidden) {
                hideTranslateDialogs.add(dialogId);
                translatingDialogs.remove(dialogId);
            } else {
                hideTranslateDialogs.remove(dialogId);
            }
        }

        if (wasHidden != hidden) {
            if (hidden) cancelTranslations(dialogId);
            else invalidateChatDialogEpoch(dialogId);
            saveTranslatingDialogsCache();
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, dialogId, isTranslatingDialog(dialogId));
        }
    }

    public void setHideTranslateDialog(long dialogId, boolean hide) {
        setHideTranslateDialog(dialogId, hide, false);
    }

    public void setHideTranslateDialog(long dialogId, boolean hide, boolean doNotNotify) {
        if (hide) cancelTranslations(dialogId);
        TLRPC.TL_messages_togglePeerTranslations req = new TLRPC.TL_messages_togglePeerTranslations();
        req.peer = getMessagesController().getInputPeer(dialogId);
        req.disabled = hide;
        getConnectionsManager().sendRequest(req, null);

        TLRPC.ChatFull chatFull = getMessagesController().getChatFull(-dialogId);
        if (chatFull != null) {
            chatFull.translations_disabled = hide;
            getMessagesStorage().updateChatInfo(chatFull, true);
        }
        TLRPC.UserFull userFull = getMessagesController().getUserFull(dialogId);
        if (userFull != null) {
            userFull.translations_disabled = hide;
            getMessagesStorage().updateUserInfo(userFull, true);
        }

        synchronized (this) {
            if (hide) {
                hideTranslateDialogs.add(dialogId);
                translatingDialogs.remove(dialogId);
            } else {
                hideTranslateDialogs.remove(dialogId);
            }
        }
        saveTranslatingDialogsCache();

        if (!doNotNotify) {
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, dialogId, isTranslatingDialog(dialogId));
        }
    }

    private static final List<String> languagesOrder = Arrays.asList(
        "en", "ar", "zh", "fr", "de", "it", "ja", "ko", "pt", "ru", "es", "uk"
    );

    private static final List<String> allLanguages = Arrays.asList(
        "af", "sq", "am", "ar", "hy", "az", "eu", "be", "bn", "bs", "bg", "ca",
        "ceb", "zh-cn", "zh", "zh-tw", "co", "hr", "cs", "da", "nl", "en", "eo",
        "et", "fi", "fr", "fy", "gl", "ka", "de", "el", "gu", "ht", "ha", "haw",
        "he", "hi", "hmn", "hu", "is", "ig", "id", "ga", "it", "ja", "jv",
        "kn", "kk", "km", "rw", "ko", "ku", "ky", "lo", "la", "lv", "lt", "lb",
        "mk", "mg", "ms", "ml", "mt", "mi", "mr", "mn", "my", "ne", "no", "ny",
        "or", "ps", "fa", "pl", "pt", "pt-br", "pa", "ro", "ru", "sm", "gd", "sr", "st",
        "sn", "sd", "si", "sk", "sl", "so", "es", "su", "sw", "sv", "tl", "tg",
        "ta", "tt", "te", "th", "tr", "tk", "uk", "ur", "ug", "uz", "vi", "cy",
        "xh", "yi", "yo", "zu"
    );

    public static class Language {
        public String code;
        public String displayName;
        public String ownDisplayName;

        public String q;
    }

    public static ArrayList<Language> getLanguages() {
        ArrayList<Language> result = new ArrayList<>();
        for (int i = 0; i < allLanguages.size(); ++i) {
            Language language = new Language();
            language.code = allLanguages.get(i);
            if ("no".equals(language.code)) {
                language.code = "nb";
            }
            language.displayName = TranslateAlert2.capitalFirst(TranslateAlert2.languageName(language.code));
            language.ownDisplayName = TranslateAlert2.capitalFirst(TranslateAlert2.systemLanguageName(language.code, true));
            if (language.displayName == null) {
                continue;
            }
            language.q = (language.displayName + " " + (language.ownDisplayName == null ? "" : language.ownDisplayName)).toLowerCase();
            result.add(language);
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            Collator collator = Collator.getInstance(Locale.getDefault());
            Collections.sort(result, (lng1, lng2) -> collator.compare(lng1.displayName, lng2.displayName));
        } else {
            Collections.sort(result, Comparator.comparing(lng -> lng.displayName));
        }
        return result;
    }

    private static LinkedHashSet<String> suggestedLanguageCodes = null;
    public static void invalidateSuggestedLanguageCodes() {
        suggestedLanguageCodes = null;
    }
    public static void analyzeSuggestedLanguageCodes() {
        LinkedHashSet<String> langs = new LinkedHashSet<>();
        try {
            langs.add(LocaleController.getInstance().getCurrentLocaleInfo().pluralLangCode);
        } catch (Exception e1) {
            FileLog.e(e1);
        }
        try {
            langs.add(Resources.getSystem().getConfiguration().locale.getLanguage());
        } catch (Exception e2) {
            FileLog.e(e2);
        }
        try {
            langs.addAll(RestrictedLanguagesSelectActivity.getRestrictedLanguages());
        } catch (Exception e3) {
            FileLog.e(e3);
        }
        try {
            InputMethodManager imm = (InputMethodManager) ApplicationLoader.applicationContext.getSystemService(Context.INPUT_METHOD_SERVICE);
            List<InputMethodInfo> ims = imm.getEnabledInputMethodList();
            for (InputMethodInfo method : ims) {
                List<InputMethodSubtype> submethods = imm.getEnabledInputMethodSubtypeList(method, true);
                for (InputMethodSubtype submethod : submethods) {
                    if ("keyboard".equals(submethod.getMode())) {
                        String currentLocale = submethod.getLocale();
                        if (currentLocale != null && currentLocale.contains("_")) {
                            currentLocale = currentLocale.split("_")[0];
                        }
                        if (TranslateAlert2.languageName(currentLocale) != null) {
                            langs.add(currentLocale);
                        }
                    }
                }
            }
        } catch (Exception e4) {
            FileLog.e(e4);
        }
        suggestedLanguageCodes = langs;
    }

    public static ArrayList<Language> getSuggestedLanguages(String except) {
        ArrayList<Language> result = new ArrayList<>();
        if (suggestedLanguageCodes == null) {
            analyzeSuggestedLanguageCodes();
            if (suggestedLanguageCodes == null) {
                return result;
            }
        }
        Iterator<String> i = suggestedLanguageCodes.iterator();
        while (i.hasNext()) {
            final String code = i.next();
            if (TextUtils.equals(code, except) || "no".equals(except) && "nb".equals(code) || "nb".equals(except) && "no".equals(code)) {
                continue;
            }
            Language language = new Language();
            language.code = code;
            if ("no".equals(language.code)) {
                language.code = "nb";
            }
            language.displayName = TranslateAlert2.capitalFirst(TranslateAlert2.languageName(language.code));
            language.ownDisplayName = TranslateAlert2.capitalFirst(TranslateAlert2.systemLanguageName(language.code, true));
            if (language.displayName == null) {
                continue;
            }
            language.q = (language.displayName + " " + language.ownDisplayName).toLowerCase();
            result.add(language);
        }
        return result;
    }

    public static ArrayList<LocaleController.LocaleInfo> getLocales() {
        HashMap<String, LocaleController.LocaleInfo> languages = LocaleController.getInstance().languagesDict;
        ArrayList<LocaleController.LocaleInfo> locales = new ArrayList<>(languages.values());
        for (int i = 0; i < locales.size(); ++i) {
            LocaleController.LocaleInfo locale = locales.get(i);
            if (locale == null || locale.shortName != null && locale.shortName.endsWith("_raw") || !"remote".equals(locale.pathToFile)) {
                locales.remove(i);
                i--;
            }
        }

        final LocaleController.LocaleInfo currentLocale = LocaleController.getInstance().getCurrentLocaleInfo();
        Comparator<LocaleController.LocaleInfo> comparator = (o, o2) -> {
            if (o == currentLocale) {
                return -1;
            } else if (o2 == currentLocale) {
                return 1;
            }
            final int index1 = languagesOrder.indexOf(o.pluralLangCode);
            final int index2 = languagesOrder.indexOf(o2.pluralLangCode);
            if (index1 >= 0 && index2 >= 0) {
                return index1 - index2;
            } else if (index1 >= 0) {
                return -1;
            } else if (index2 >= 0) {
                return 1;
            }
            if (o.serverIndex == o2.serverIndex) {
                return o.name.compareTo(o2.name);
            }
            if (o.serverIndex > o2.serverIndex) {
                return 1;
            } else if (o.serverIndex < o2.serverIndex) {
                return -1;
            }
            return 0;
        };
        Collections.sort(locales, comparator);

        return locales;
    }

    public void checkRestrictedLanguagesUpdate() {
        synchronized (this) {
            translatableDialogMessages.clear();

            ArrayList<Long> toNotify = new ArrayList<>();
            for (long dialogId : translatableDialogs) {
                String language = detectedDialogLanguage.get(dialogId);
                if (language != null && isLanguageRestricted(language)) {
                    cancelTranslations(dialogId);
                    translatingDialogs.remove(dialogId);
                    toNotify.add(dialogId);
                }
            }
            translatableDialogs.clear();
            saveTranslatingDialogsCache();

            for (long dialogId : toNotify) {
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogTranslate, dialogId, false);
            }
        }
    }

    @Nullable
    public String getDialogDetectedLanguage(long dialogId) {
        return detectedDialogLanguage.get(dialogId);
    }

    public void checkTranslation(MessageObject messageObject, boolean onScreen) {
        checkTranslation(messageObject, onScreen, false);
    }

    private void checkTranslation(MessageObject messageObject, boolean onScreen, boolean keepReply) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }

        final long dialogId = messageObject.getDialogId();

        if (onScreen && messageObject.messageOwner.summarizedOpen && messageObject.messageOwner.summaryText == null && !isTranslatingDialog(messageObject.getDialogId())) {
            final MessageObject finalMessageObject = messageObject;
            pushToSummarize(finalMessageObject, null, (text) -> {
                finalMessageObject.messageOwner.summaryText = text;
                if (text == null) {
                    finalMessageObject.messageOwner.summarizedOpen = false;
                }

                getMessagesStorage().updateMessageCustomParams(dialogId, finalMessageObject.messageOwner);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject, true);
            });
        }

        if (!isFeatureAvailable(dialogId)) {
            return;
        }

        if (!keepReply && messageObject.replyMessageObject != null) {
            checkTranslation(messageObject.replyMessageObject, onScreen, true);
        }

        if (!isTranslatable(messageObject)) {
            return;
        }

        if (!isTranslatingDialog(dialogId)) {
            checkLanguage(messageObject);
            return;
        }

        if (isTranslateDialogHidden(dialogId)) {
            return;
        }

        final String language = getDialogTranslateTo(dialogId);
        if (useLocalChatTranslation()) {
            rememberDetectedLanguage(messageObject);
            if (onScreen) checkLocalTranslation(messageObject, language, keepReply);
            return;
        }
        MessageObject potentialReplyMessageObject;
        if (!keepReply && messageObject.type != MessageObject.TYPE_ARTICLE
                && !hasCurrentChatTranslation(messageObject, language)
                && (potentialReplyMessageObject = findReplyMessageObject(messageObject)) != null
                && !(messageObject.messageOwner.voiceTranscriptionOpen && messageObject.messageOwner.voiceTranscriptionFinal)) {
            messageObject.messageOwner.translatedToLanguage = potentialReplyMessageObject.messageOwner.translatedToLanguage;
            messageObject.messageOwner.translatedText = potentialReplyMessageObject.messageOwner.translatedText;
            messageObject.messageOwner.translatedPoll = potentialReplyMessageObject.messageOwner.translatedPoll;

        }

        if (onScreen && isTranslatingDialog(dialogId)) {
            final MessageObject finalMessageObject = messageObject;
            final Object epoch = chatEngineEpoch;
            final Object dialogEpoch = chatDialogEpoch(dialogId);
            final long owner = getUserConfig().getClientUserId();
            if (finalMessageObject.type == MessageObject.TYPE_ARTICLE) {
                if (finalMessageObject.messageOwner.translatedRichMessage == null || !language.equals(finalMessageObject.messageOwner.translatedToLanguage)) {
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslating, finalMessageObject);
                    pushRichMessageToTranslate(finalMessageObject, language, (id, rich, lang) -> {
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, language, false)) return;
                        if (rich == null) {
                            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject);
                            return;
                        }
                        if (finalMessageObject.getId() != id) {
                        }
                        finalMessageObject.messageOwner.translatedToLanguage = lang;
                        finalMessageObject.messageOwner.translatedText = null;
                        finalMessageObject.messageOwner.translatedVoiceTranscription = null;
                        finalMessageObject.messageOwner.translatedPoll = null;
                        finalMessageObject.messageOwner.translatedRichMessage = rich;
                        if (keepReply) {
                            keepReplyMessage(finalMessageObject);
                        }

                        getMessagesStorage().updateMessageCustomParams(dialogId, finalMessageObject.messageOwner);
                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject);

                        ArrayList<MessageObject> dialogMessages = messagesController.dialogMessage.get(dialogId);
                        if (dialogMessages != null) {
                            for (int i = 0; i < dialogMessages.size(); ++i) {
                                MessageObject dialogMessage = dialogMessages.get(i);
                                if (dialogMessage != null && dialogMessage.getId() == finalMessageObject.getId()) {
                                    dialogMessage.messageOwner.translatedToLanguage = lang;
                                    dialogMessage.messageOwner.translatedRichMessage = rich;
                                    if (dialogMessage.updateTranslation()) {
                                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, 0);
                                    }
                                    break;
                                }
                            }
                        }
                    });
                }
            } else if (finalMessageObject.messageOwner.summarizedOpen) {
                if (finalMessageObject.messageOwner.translatedSummaryText == null || !language.equals(finalMessageObject.messageOwner.translatedSummaryLanguage)) {
                    pushToSummarize(finalMessageObject, language, text -> {
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, language, false)) return;
                        finalMessageObject.messageOwner.translatedSummaryLanguage = text != null ? language : null;
                        finalMessageObject.messageOwner.translatedSummaryText = text;
                        if (text == null) {
                            finalMessageObject.messageOwner.summarizedOpen = false;
                        }

                        getMessagesStorage().updateMessageCustomParams(dialogId, finalMessageObject.messageOwner);
                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject, true);
                    });
                }
            } else if (!hasCurrentChatTranslation(finalMessageObject, language)) {
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslating, finalMessageObject);
                if (MessageObject.getMedia(finalMessageObject) instanceof TLRPC.TL_messageMediaPoll) {
                    pushPollToTranslate(finalMessageObject, language, (id, poll, lang) -> {
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, language, false)) return;
                        if (poll == null) {
                            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject);
                            return;
                        }
                        if (finalMessageObject.getId() != id) {
                        }
                        finalMessageObject.messageOwner.translatedToLanguage = lang;
                        finalMessageObject.messageOwner.translatedText = null;
                        finalMessageObject.messageOwner.translatedVoiceTranscription = null;
                        finalMessageObject.messageOwner.translatedPoll = poll;
                        if (keepReply) {
                            keepReplyMessage(finalMessageObject);
                        }

                        getMessagesStorage().updateMessageCustomParams(dialogId, finalMessageObject.messageOwner);
                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject);

                        ArrayList<MessageObject> dialogMessages = messagesController.dialogMessage.get(dialogId);
                        if (dialogMessages != null) {
                            for (int i = 0; i < dialogMessages.size(); ++i) {
                                MessageObject dialogMessage = dialogMessages.get(i);
                                if (dialogMessage != null && dialogMessage.getId() == finalMessageObject.getId()) {
                                    dialogMessage.messageOwner.translatedToLanguage = lang;
                                    dialogMessage.messageOwner.translatedText = null;
                                    dialogMessage.messageOwner.translatedVoiceTranscription = null;
                                    dialogMessage.messageOwner.translatedPoll = poll;
                                    if (dialogMessage.updateTranslation()) {
                                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, 0);
                                    }
                                    break;
                                }
                            }
                        }
                    });
                } else if (!(finalMessageObject.messageOwner.voiceTranscriptionOpen && finalMessageObject.messageOwner.voiceTranscriptionFinal) && applyNewsTranslation(finalMessageObject.messageOwner)) {
                    // [NEWS-TRANSLATE] News has this post translated already
                    if (keepReply) {
                        keepReplyMessage(finalMessageObject);
                    }
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject);
                } else {
                    final TLRPC.Message requestedOwner = finalMessageObject.messageOwner;
                    final String requestedText = requestedOwner.message;
                    final String requestedTranscript = requestedOwner.voiceTranscription;
                    final ArrayList<TLRPC.MessageEntity> requestedEntities = requestedOwner.entities;
                    pushToTranslate(finalMessageObject, language, (isTranscription, id, text, lang) -> {
                        final String expectedText = isTranscription ? requestedTranscript : requestedText;
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, language, false)
                                || finalMessageObject.messageOwner != requestedOwner
                                || !matchesChatTextSource(finalMessageObject, dialogId, id, isTranscription, expectedText, requestedEntities))
                            return;
                        if (text == null) {
                            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject);
                            return; // Failed items must not erase successful results.
                        }
                        finalMessageObject.messageOwner.translatedToLanguage = lang;
                        if (text instanceof RovegramLocalTranslationText) {
                            currentChatFallbacks.put((RovegramLocalTranslationText) text, true);
                        }
                        if (isTranscription) {
                            finalMessageObject.messageOwner.translatedVoiceTranscription = text;
                        } else {
                            finalMessageObject.messageOwner.translatedText = text;
                        }
                        finalMessageObject.messageOwner.translatedPoll = null;
                        if (keepReply) {
                            if (text instanceof RovegramLocalTranslationText) RovegramLocalReplyCache.put(currentAccount, getUserConfig().getClientUserId(), finalMessageObject);
                            else keepReplyMessage(finalMessageObject);
                        }

                        getMessagesStorage().updateMessageCustomParams(dialogId, finalMessageObject.messageOwner);
                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, finalMessageObject);

                        ArrayList<MessageObject> dialogMessages = messagesController.dialogMessage.get(dialogId);
                        if (dialogMessages != null) {
                            for (int i = 0; i < dialogMessages.size(); ++i) {
                                MessageObject dialogMessage = dialogMessages.get(i);
                                if (matchesChatTextSource(dialogMessage, dialogId, id, isTranscription, expectedText, requestedEntities)) {
                                    dialogMessage.messageOwner.translatedToLanguage = lang;
                                    if (isTranscription) {
                                        dialogMessage.messageOwner.translatedVoiceTranscription = text;
                                    } else {
                                        dialogMessage.messageOwner.translatedText = text;
                                    }
                                    dialogMessage.messageOwner.translatedPoll = null;
                                    if (dialogMessage.updateTranslation()) {
                                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, 0);
                                    }
                                    break;
                                }
                            }
                        }
                    });
                }
            } else if (keepReply) {
                keepReplyMessage(messageObject);
            }
        }
    }

    /** Local results use upstream notifications/rendering with a bounded process-only cache. */
    private void checkLocalTranslation(MessageObject message, String language, boolean keepReply) {
        // ML Kit text translation does not synthesize rich articles, polls or voice transcripts.
        final String source = message.messageOwner.message;
        if (TextUtils.isEmpty(source) || message.type == MessageObject.TYPE_ARTICLE || MessageObject.getMedia(message) instanceof TLRPC.TL_messageMediaPoll) return;
        if (hasCurrentChatTranslation(message, language)) return;
        final long dialogId = message.getDialogId();
        final long owner = getUserConfig().getClientUserId();
        final Object epoch = chatEngineEpoch;
        final Object dialogEpoch = chatDialogEpoch(dialogId);
        boolean wasLoading = localChatQueue().contains(dialogId, message.getId());
        localChatQueue().enqueue(dialogId, message.getId(), source, message.messageOwner.originalLanguage, language, new RovegramChatTranslationQueue.Callback() {
            private boolean valid() {
                return chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, language, true)
                    && TextUtils.equals(source, message.messageOwner.message);
            }
            @Override public void success(String text) {
                if (!valid()) return;
                TLRPC.TL_textWithEntities translated = new RovegramLocalTranslationText();
                translated.text = text; // Original entity offsets are invalid after translation.
                message.messageOwner.translatedText = translated;
                message.messageOwner.translatedToLanguage = language;
                message.messageOwner.translatedPoll = null;
                if (keepReply) RovegramLocalReplyCache.put(currentAccount, owner, message);
                // ChatActivity applies the result and rebuilds the native cell when notified.
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, message);
            }
            @Override public void error(boolean needsModels, boolean unsupported) {
                if (!valid()) return;
                if (unsupported) {
                    // An unsupported individual text keeps its original without stopping the chat.
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, message);
                    return;
                }
                toggleTranslatingDialog(dialogId, false); // Stops the queue and restores originals; tap banner to retry.
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR,
                    getString(needsModels ? R.string.RovegramTranslationConsent : unsupported ? R.string.RovegramTranslationUnsupported : R.string.RovegramTranslationError));
            }
        });
        if (!wasLoading && localChatQueue().contains(dialogId, message.getId())) NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslating, message);
    }

    private synchronized void retireStagedEdit(HashMap<Long, ArrayList<PendingTranslation>> map, long dialogId, int id) {
        ArrayList<PendingTranslation> batches = map.get(dialogId);
        if (batches == null) return;
        for (int i = batches.size() - 1; i >= 0; --i) {
            PendingTranslation batch = batches.get(i);
            int at = batch.messageIds.indexOf(id);
            if (at < 0) continue;
            batch.messageIds.remove(at);
            TLRPC.TL_textWithEntities removed = batch.messageTexts.remove(at);
            batch.callbacks.remove(at);
            batch.symbolsCount = Math.max(0, batch.symbolsCount - (removed.text == null ? 0 : removed.text.length()));
            if (batch.messageIds.isEmpty()) {
                if (batch.runnable != null) AndroidUtilities.cancelRunOnUIThread(batch.runnable);
                batch.runnable = null;
                batches.remove(i);
            }
        }
        if (batches.isEmpty()) map.remove(dialogId);
    }

    public void invalidateTranslation(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }
        // Server edits may arrive on the updates queue. Serialize retirement with the UI
        // debounce-to-RPC handoff before the edited object is presented on that queue.
        AndroidUtilities.executeOnUIThread(() -> invalidateEditedTranslationOnUI(messageObject));
    }

    private void invalidateEditedTranslationOnUI(MessageObject messageObject) {
        final long dialogId = messageObject.getDialogId();
        final int messageId = messageObject.getId();
        retireStagedEdit(pendingTranslations, dialogId, messageId);
        retireStagedEdit(pendingTranscriptionsTranslations, dialogId, messageId);
        if (inlineTranslations != null) inlineTranslations.invalidate(messageObject);
        if (officialTextRequests != null) officialTextRequests.cancel(dialogId, messageObject.getId());
        if (localChatQueue != null) localChatQueue.cancel(dialogId, messageObject.getId());
        RovegramLocalReplyCache.remove(currentAccount, getUserConfig().getClientUserId(), dialogId, messageObject.getId());
        if (!isFeatureAvailable(dialogId)) {
            return;
        }
        messageObject.messageOwner.translatedToLanguage = null;
        messageObject.messageOwner.translatedText = null;
        messageObject.messageOwner.translatedVoiceTranscription = null;
        messageObject.messageOwner.translatedPoll = null;
        messageObject.messageOwner.summaryText = null;
        messageObject.messageOwner.translatedSummaryText = null;
        messageObject.messageOwner.translatedSummaryLanguage = null;
        getMessagesStorage().updateMessageCustomParams(dialogId, messageObject.messageOwner);
        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.messageTranslated, messageObject, false, isTranslatingDialog(dialogId));
        });
    }

    public void checkDialogMessage(long dialogId) {
        if (isFeatureAvailable(dialogId)) {
            checkDialogMessageSure(dialogId);
        }
    }

    public void checkDialogMessageSure(long dialogId) {
        if (!translatingDialogs.get(dialogId, isChatAutoTranslated(dialogId))) {
            return;
        }
        if (useLocalChatTranslation()) return;
        final ArrayList<MessageObject> live = messagesController.dialogMessage.get(dialogId);
        if (live == null) return;
        final ArrayList<MessageObject> snapshot = new ArrayList<>(live);
        final Object epoch = chatEngineEpoch;
        final Object dialogEpoch = chatDialogEpoch(dialogId);
        final long owner = getUserConfig().getClientUserId();
        final String target = getDialogTranslateTo(dialogId);
        final ArrayList<TLRPC.Message> owners = new ArrayList<>();
        final ArrayList<Integer> ids = new ArrayList<>();
        final ArrayList<String> sources = new ArrayList<>();
        for (MessageObject message : snapshot) {
            TLRPC.Message m = message == null || message.getDialogId() != dialogId ? null : message.messageOwner;
            // A result already held in memory wins over persisted custom params.
            if (m != null && (m.translatedText != null || m.translatedPoll != null ||
                    m.translatedRichMessage != null || m.translatedVoiceTranscription != null)) m = null;
            owners.add(m);
            ids.add(m == null ? 0 : message.getId());
            sources.add(m == null ? null : m.message);
        }
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            ArrayList<TLRPC.Message> customProps = new ArrayList<>();
            for (int i = 0; i < ids.size(); ++i) {
                customProps.add(owners.get(i) == null ? null :
                        getMessagesStorage().getMessageWithCustomParamsOnlyInternal(ids.get(i), dialogId));
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, target, false)) return;
                final ArrayList<MessageObject> current = messagesController.dialogMessage.get(dialogId);
                if (current == null) return;
                boolean updated = false;
                for (int i = 0; i < snapshot.size(); ++i) {
                    MessageObject dialogMessage = snapshot.get(i);
                    TLRPC.Message m = owners.get(i);
                    TLRPC.Message props = customProps.get(i);
                    if (m == null || props == null || !current.contains(dialogMessage) || dialogMessage.messageOwner != m ||
                            dialogMessage.getId() != ids.get(i) || dialogMessage.getDialogId() != dialogId ||
                            !TextUtils.equals(sources.get(i), m.message) || !TextUtils.equals(target, props.translatedToLanguage) ||
                            m.translatedText != null || m.translatedPoll != null || m.translatedRichMessage != null ||
                            m.translatedVoiceTranscription != null) continue;
                    dialogMessage.messageOwner.translatedText = props.translatedText;
                    dialogMessage.messageOwner.translatedPoll = props.translatedPoll;
                    dialogMessage.messageOwner.translatedToLanguage = props.translatedToLanguage;
                    if (dialogMessage.updateTranslation(false)) {
                        updated = true;
                    }
                }
                if (updated) {
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, 0);
                }
            });
        });
    }


    public void cleanup() {
        clearChatDialogEpochs(false);
        chatEngineEpoch = new Object();
        currentChatFallbacks.clear();
        synchronized (newsTranslations) {
            newsTranslations.clear();
        }
        cancelAllTranslations();
        RovegramLocalTranslator.clearAccount(currentAccount);
        resetTranslatingDialogsCache();

        translatingDialogs.clear();
        translatableDialogs.clear();
        translatableDialogMessages.clear();
        translateDialogLanguage.clear();
        detectedDialogLanguage.clear();
        keptReplyMessageObjects.clear();
        hideTranslateDialogs.clear();
    }

    public void reset() {
        translatableDialogMessages.clear();
        detectedDialogLanguage.clear();
    }

    private static String getDetectLanguageText(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return null;
        }
        if (!TextUtils.isEmpty(messageObject.messageOwner.message)) {
            return messageObject.messageOwner.message;
        }
        if (messageObject.type == MessageObject.TYPE_ARTICLE && !TextUtils.isEmpty(messageObject.messageText)) {
            return messageObject.messageText.toString();
        }
        return null;
    }

    /** Refresh legacy dialog hints from known source text without running detection or posting UI events. */
    private void rememberDetectedLanguage(MessageObject messageObject) {
        final String language = messageObject.messageOwner.originalLanguage;
        if (language != null && !UNKNOWN_LANGUAGE.equals(language) &&
            RovegramTranslationPolicy.hasLanguageText(getDetectLanguageText(messageObject))) {
            detectedDialogLanguage.put(messageObject.getDialogId(), language);
        }
    }

    private ArrayList<Integer> pendingLanguageChecks = new ArrayList<>();
    private void checkLanguage(MessageObject messageObject) {
        if (!LanguageDetector.hasSupport()) {
            return;
        }
        final String detectText = getDetectLanguageText(messageObject);
        if (!isTranslatable(messageObject) || messageObject.messageOwner == null || !RovegramTranslationPolicy.hasLanguageText(detectText)) {
            return;
        }
        if (messageObject.messageOwner.originalLanguage != null) {
            checkDialogTranslatable(messageObject);
            return;
        }

        final long dialogId = messageObject.getDialogId();
        final int hash = hash(messageObject);
        if (isDialogTranslatable(dialogId)) {
            return;
        }
        if (pendingLanguageChecks.contains(hash)) {
            return;
        }

        pendingLanguageChecks.add(hash);

        Utilities.stageQueue.postRunnable(() -> {
            LanguageDetector.detectLanguage(detectText, lng -> AndroidUtilities.runOnUIThread(() -> {
                String detectedLanguage = lng;
                if (detectedLanguage == null) {
                    detectedLanguage = UNKNOWN_LANGUAGE;
                }
                messageObject.messageOwner.originalLanguage = detectedLanguage;
                getMessagesStorage().updateMessageCustomParams(dialogId, messageObject.messageOwner);
                pendingLanguageChecks.remove((Integer) hash);
                checkDialogTranslatable(messageObject);
            }), err -> AndroidUtilities.runOnUIThread(() -> {
                messageObject.messageOwner.originalLanguage = UNKNOWN_LANGUAGE;
                getMessagesStorage().updateMessageCustomParams(dialogId, messageObject.messageOwner);
                pendingLanguageChecks.remove((Integer) hash);
            }));
        });
    }

    private void checkDialogTranslatable(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }

        final long dialogId = messageObject.getDialogId();
        TranslatableDecision translatableMessages = translatableDialogMessages.get(dialogId);
        if (translatableMessages == null) {
            translatableDialogMessages.put(dialogId, translatableMessages = new TranslatableDecision());
        }

        final boolean isUnknown = isTranslatable(messageObject) && (
            messageObject.messageOwner.originalLanguage == null ||
            UNKNOWN_LANGUAGE.equals(messageObject.messageOwner.originalLanguage)
        );
        final boolean translatable = (
            isTranslatable(messageObject) &&
            messageObject.messageOwner.originalLanguage != null &&
            !UNKNOWN_LANGUAGE.equals(messageObject.messageOwner.originalLanguage) &&
            !isLanguageRestricted(messageObject.messageOwner.originalLanguage)
        );

        if (isUnknown) {
            translatableMessages.unknown.add(messageObject.getId());
        } else {
            (translatable ? translatableMessages.certainlyTranslatable : translatableMessages.certainlyNotTranslatable).add(messageObject.getId());
        }

        if (!isUnknown) {
            rememberDetectedLanguage(messageObject);
        }

        final int translatableCount = translatableMessages.certainlyTranslatable.size();
        final int unknownCount = translatableMessages.unknown.size();
        final int notTranslatableCount = translatableMessages.certainlyNotTranslatable.size();
        final int totalCount = translatableCount + unknownCount + notTranslatableCount;
        final boolean autotranslation = isChatAutoTranslated(dialogId);
        if (
            totalCount >= (autotranslation ? REQUIRED_TOTAL_MESSAGES_CHECKED_AUTOTRANSLATE : REQUIRED_TOTAL_MESSAGES_CHECKED) &&
            (autotranslation ?
                translatableCount >= REQUIRED_MIN_MESSAGES_TRANSLATABLE_AUTOTRANSLATE :
                (translatableCount / (float) (translatableCount + notTranslatableCount)) >= REQUIRED_PERCENTAGE_MESSAGES_TRANSLATABLE
            ) &&
            (unknownCount / (float) totalCount) < (autotranslation ? REQUIRED_MIN_PERCENTAGE_MESSAGES_UNKNOWN_AUTOTRANSLATE : REQUIRED_MIN_PERCENTAGE_MESSAGES_UNKNOWN)
        ) {
            translatableDialogs.add(dialogId);
            translatableDialogMessages.remove((Long) dialogId);
            AndroidUtilities.runOnUIThread(() -> {
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogIsTranslatable, dialogId);
            }, 450);
        }
    }

    private final HashMap<Long, ArrayList<PendingTranslation>> pendingTranslations = new HashMap<>();
    private final HashMap<Long, ArrayList<PendingTranslation>> pendingTranscriptionsTranslations = new HashMap<>();

    private final HashSet<Integer> loadingSummarizations = new HashSet<>();

    private void pushToSummarize(
        MessageObject message,
        @Nullable String language,
        Utilities.Callback<TLRPC.TL_textWithEntities> callback
    ) {
        final int id = Objects.hash(message.getDialogId(), message.getId(), language != null ? 1 : 0);
        if (loadingSummarizations.contains(id)) return;

        loadingSummarizations.add(id);

        final TLRPC.TL_messages_summarizeText req = new TLRPC.TL_messages_summarizeText();
        req.peer = MessagesController.getInstance(currentAccount).getInputPeer(message.getDialogId());
        req.id = message.getId();
        if (language != null) {
            req.flags |= TLObject.FLAG_0;
            req.to_lang = normalizeLanguage(language);
        }
        ConnectionsManager.getInstance(currentAccount).sendRequestTyped(req, AndroidUtilities::runOnUIThread, (res, err) -> {
            if (res != null) {
                loadingSummarizations.remove(id);
                callback.run(res);
            } else if (err != null) {
                if ("SUMMARY_FLOOD_PREMIUM".equalsIgnoreCase(err.text)) {
                    final BaseFragment lastFragment = LaunchActivity.getSafeLastFragment();
                    if (lastFragment != null) {
                        BulletinFactory.of(lastFragment)
                            .createSimpleBulletin(R.raw.star_premium_2, getString(R.string.SummaryLimit), getString(R.string.SummaryLimitUpgrade), () -> {
                                lastFragment.presentFragment(new PremiumPreviewFragment("summarize_limit"));
                            })
                            .setDuration(Bulletin.DURATION_PROLONG)
                            .show(true);
                    }
                }
                loadingSummarizations.remove(id);
                callback.run(null);
            }
        });
    }

    private abstract static class PendingChatBatch {
        Runnable runnable;
        final ArrayList<Integer> messageIds = new ArrayList<>();
        int reqId = -1;
    }

    private static <T extends PendingChatBatch> boolean containsChatBatch(HashMap<Long, ArrayList<T>> map,
                                                                         long dialogId, int messageId) {
        ArrayList<T> batches = map.get(dialogId);
        if (batches != null) {
            for (T batch : batches) if (batch.messageIds.contains(messageId)) return true;
        }
        return false;
    }

    private static <T extends PendingChatBatch> boolean detachChatBatch(HashMap<Long, ArrayList<T>> map,
                                                                        long dialogId, T batch) {
        ArrayList<T> batches = map.get(dialogId);
        if (batches == null || !batches.remove(batch)) return false;
        if (batches.isEmpty()) map.remove(dialogId);
        return true;
    }

    private static <T extends PendingChatBatch> boolean takeStagedChatBatch(HashMap<Long, ArrayList<T>> map,
                                                                            long dialogId, T batch, Runnable timer) {
        return batch.runnable == timer && detachChatBatch(map, dialogId, batch);
    }

    private static <T extends PendingChatBatch> void trackInFlightChatBatch(HashMap<Long, ArrayList<T>> map,
                                                                            long dialogId, T batch) {
        ArrayList<T> batches = map.get(dialogId);
        if (batches == null) map.put(dialogId, batches = new ArrayList<>());
        batches.add(batch);
    }

    private <T extends PendingChatBatch> void cancelChatBatches(HashMap<Long, ArrayList<T>> map, long dialogId) {
        ArrayList<T> batches = map.remove(dialogId);
        if (batches == null) return;
        for (T batch : batches) {
            if (batch.runnable != null) AndroidUtilities.cancelRunOnUIThread(batch.runnable);
            if (batch.reqId != -1) getConnectionsManager().cancelRequest(batch.reqId, true);
        }
    }

    private <T extends PendingChatBatch> void cancelAllChatBatches(HashMap<Long, ArrayList<T>> map) {
        for (Long dialogId : new ArrayList<>(map.keySet())) cancelChatBatches(map, dialogId);
    }

    private static class PendingTranslation extends PendingChatBatch {
        ArrayList<TLRPC.TL_textWithEntities> messageTexts = new ArrayList<>();
        ArrayList<Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String>> callbacks = new ArrayList<>();
        String language;

        int delay = GROUPING_TRANSLATIONS_TIMEOUT;
        int symbolsCount;
    }

    private void pushToTranslate(
        MessageObject message,
        String language,
        Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String> callback
    ) {
        if (message == null || message.messageOwner == null || message.getId() < 0 || callback == null) {
            return;
        }

        final boolean isTranscription = message.messageOwner.voiceTranscription != null && message.messageOwner.voiceTranscriptionFinal && message.messageOwner.voiceTranscriptionOpen;
        final long dialogId = message.getDialogId();
        if (officialTextRequests != null && officialTextRequests.contains(dialogId, message.getId())) return;

        final HashMap<Long, ArrayList<PendingTranslation>> pendingTranslations = isTranscription ? pendingTranscriptionsTranslations : this.pendingTranslations;

        final TLRPC.TL_textWithEntities source = new TLRPC.TL_textWithEntities();
        if (isTranscription) {
            source.text = message.messageOwner.voiceTranscription;
            if (TextUtils.isEmpty(source.text)) return;
        } else {
            source.text = message.messageOwner.message;
            source.entities = message.messageOwner.entities;
        }

        PendingTranslation pendingTranslation;
        synchronized (this) {
            if (containsChatBatch(pendingTranslations, dialogId, message.getId())) return;
            ArrayList<PendingTranslation> dialogPendingTranslations = pendingTranslations.get(dialogId);
            if (dialogPendingTranslations == null) {
                pendingTranslations.put(dialogId, dialogPendingTranslations = new ArrayList<>());
            }

            if (dialogPendingTranslations.isEmpty()) {
                dialogPendingTranslations.add(pendingTranslation = new PendingTranslation());
            } else {
                pendingTranslation = dialogPendingTranslations.get(dialogPendingTranslations.size() - 1);
            }

            int messageSymbolsCount = 0;
            if (isTranscription) {
                messageSymbolsCount = message.messageOwner.voiceTranscription == null ? 0 : message.messageOwner.voiceTranscription.length();
            } else if (message.messageOwner != null && message.messageOwner.message != null) {
                messageSymbolsCount = message.messageOwner.message.length();
            } else if (message.caption != null) {
                messageSymbolsCount = message.caption.length();
            } else if (message.messageText != null) {
                messageSymbolsCount = message.messageText.length();
            }

            if (pendingTranslation.runnable != null && (pendingTranslation.symbolsCount + messageSymbolsCount >= MAX_SYMBOLS_PER_REQUEST ||
                pendingTranslation.messageIds.size() + 1 >= MAX_MESSAGES_PER_REQUEST)) {
                AndroidUtilities.cancelRunOnUIThread(pendingTranslation.runnable);
                AndroidUtilities.runOnUIThread(pendingTranslation.runnable); // without timeout
                dialogPendingTranslations.add(pendingTranslation = new PendingTranslation());
            }

            if (pendingTranslation.runnable != null) {
                AndroidUtilities.cancelRunOnUIThread(pendingTranslation.runnable);
            }
            pendingTranslation.messageIds.add(message.getId());
            pendingTranslation.messageTexts.add(source);
            final long owner = getUserConfig().getClientUserId();
            pendingTranslation.callbacks.add((transcription, id, result, target) -> {
                String currentSource = transcription ? message.messageOwner.voiceTranscription : message.messageOwner.message;
                if (owner == getUserConfig().getClientUserId() && TextUtils.equals(source.text, currentSource)) {
                    callback.run(transcription, id, result, target);
                }
            });
            pendingTranslation.language = language;
            pendingTranslation.symbolsCount += messageSymbolsCount;
            final PendingTranslation pendingTranslation1 = pendingTranslation;
            final Object epoch = chatEngineEpoch;
            final Object dialogEpoch = chatDialogEpoch(dialogId);
            pendingTranslation.runnable = new Runnable() {
                @Override public void run() {
                    synchronized (TranslateController.this) {
                        if (!takeStagedChatBatch(pendingTranslations, dialogId, pendingTranslation1, this)) return;
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, pendingTranslation1.language, false)) return;
                    }

                    officialTextRequests().translate(dialogId, pendingTranslation1.messageIds, pendingTranslation1.messageTexts,
                        pendingTranslation1.language, isTranscription, pendingTranslation1.callbacks);
                }
            };
            AndroidUtilities.runOnUIThread(pendingTranslation.runnable, pendingTranslation.delay);
            pendingTranslation.delay /= 2;
        }
    }

//    private void systemTranslate(String text, String fromLanguage, String toLanguage, Utilities.Callback<String> done) {
//        if (done == null) return;
//        if (fromLanguage == null) {
//            LanguageDetector.detectLanguage(text, lng -> {
//                systemTranslate(text, lng, toLanguage, done);
//            }, e -> {
//                systemTranslate(text, "en", toLanguage, done);
//            });
//            return;
//        }
//
//        checkModelInstalled(fromLanguage, () -> {
//            checkModelInstalled(toLanguage, () -> {
//
//                TranslatorOptions.Builder options = new TranslatorOptions.Builder();
//                options.setSourceLanguage(fromLanguage);
//                options.setTargetLanguage(toLanguage);
//                final Translator translator = Translation.getClient(options.build());
//
//                final long start = System.currentTimeMillis();
//                final int[] triesCount = new int[1];
//                final Runnable[] tryDownloadModelIfNeeded = new Runnable[1];
//                tryDownloadModelIfNeeded[0] = () -> {
//                    translator.downloadModelIfNeeded()
//                        .addOnSuccessListener(v -> {
//                            forceModelInstalled(fromLanguage);
//                            forceModelInstalled(toLanguage);
//
//                            final String[] lines = text.split("\n");
//                            final String[] result = new String[lines.length];
//                            final boolean[] sent = new boolean[1];
//                            final Utilities.Callback0Return<Boolean> isDone = () -> {
//                                boolean allDone = true;
//                                for (int i = 0; i < result.length; ++i) {
//                                    if (result[i] == null) {
//                                        allDone = false;
//                                        break;
//                                    }
//                                }
//                                return allDone;
//                            };
//
//                            for (int i = 0; i < lines.length; ++i) {
//                                final int index = i;
//                                final String line = lines[i];
//                                if (TextUtils.isEmpty(line) || line.replaceAll("[\\t\\n\\r]", "").isEmpty()) {
//                                    result[i] = line;
//                                    if (isDone.run() && !sent[0]) {
//                                        sent[0] = true;
//                                        AndroidUtilities.runOnUIThread(() -> {
//                                            done.run(TextUtils.join("\n", result));
//                                        });
//                                    }
//                                } else {
//                                    final long start2 = System.currentTimeMillis();
//                                    translator.translate(line)
//                                        .addOnSuccessListener(res -> {
//                                            AndroidUtilities.runOnUIThread(() -> {
//                                                result[index] = res;
//                                                if (isDone.run() && !sent[0]) {
//                                                    sent[0] = true;
//                                                    AndroidUtilities.runOnUIThread(() -> {
//                                                        done.run(TextUtils.join("\n", result));
//                                                    });
//                                                }
//                                            });
//                                        })
//                                        .addOnFailureListener(err -> {
//                                            if (!sent[0]) {
//                                                sent[0] = true;
//                                                done.run(null);
//                                            }
//                                        });
//                                }
//                            }
//                        })
//                        .addOnFailureListener(err -> {
//                            if (triesCount[0] < 3) {
//                                triesCount[0]++;
//                                AndroidUtilities.runOnUIThread(tryDownloadModelIfNeeded[0], 250);
//                                return;
//                            }
//                            done.run(null);
//                        });
//                };
//                tryDownloadModelIfNeeded[0].run();
//            });
//        });
//    }

    private final HashMap<Long, ArrayList<PendingPollTranslation>> pendingPollTranslations = new HashMap<>();

    private final HashMap<Long, ArrayList<PendingPollTranslation>> inFlightPollTranslations = new HashMap<>();

    private static class PendingPollTranslation extends PendingChatBatch {
        ArrayList<Pair<PollText, PollText>> messageTexts = new ArrayList<>();
        ArrayList<Utilities.Callback3<Integer, PollText, String>> callbacks = new ArrayList<>();
        String language;

        int delay = GROUPING_TRANSLATIONS_TIMEOUT;
        int symbolsCount;
    }

    private void pushPollToTranslate(
        MessageObject message,
        String language,
        Utilities.Callback3<Integer, PollText, String> callback
    ) {
        if (message == null || message.getId() < 0 || callback == null) {
            return;
        }

        long dialogId = message.getDialogId();

        PendingPollTranslation pendingTranslation;
        synchronized (this) {
            if (containsChatBatch(pendingPollTranslations, dialogId, message.getId())
                    || containsChatBatch(inFlightPollTranslations, dialogId, message.getId())) return;
            ArrayList<PendingPollTranslation> dialogPendingTranslations = pendingPollTranslations.get(dialogId);
            if (dialogPendingTranslations == null) {
                pendingPollTranslations.put(dialogId, dialogPendingTranslations = new ArrayList<>());
            }

            if (dialogPendingTranslations.isEmpty()) {
                dialogPendingTranslations.add(pendingTranslation = new PendingPollTranslation());
            } else {
                pendingTranslation = dialogPendingTranslations.get(dialogPendingTranslations.size() - 1);
            }

            final TLRPC.MessageMedia media = MessageObject.getMedia(message);
            if (!(media instanceof TLRPC.TL_messageMediaPoll)) {
                return;
            }
            final TLRPC.TL_messageMediaPoll mediaPoll = (TLRPC.TL_messageMediaPoll) media;
            final PollText pollText = PollText.fromPoll(mediaPoll);
            final PollText translatedText = TextUtils.equals(language, message.messageOwner.translatedToLanguage)
                    ? message.messageOwner.translatedPoll : null;
            final int messageSymbolsCount = pollText.length();

            if (pendingTranslation.runnable != null && (pendingTranslation.symbolsCount + messageSymbolsCount >= MAX_SYMBOLS_PER_REQUEST ||
                    pendingTranslation.messageIds.size() + 1 >= MAX_MESSAGES_PER_REQUEST)) {
                AndroidUtilities.cancelRunOnUIThread(pendingTranslation.runnable);
                AndroidUtilities.runOnUIThread(pendingTranslation.runnable); // without timeout
                dialogPendingTranslations.add(pendingTranslation = new PendingPollTranslation());
            }

            if (pendingTranslation.runnable != null) {
                AndroidUtilities.cancelRunOnUIThread(pendingTranslation.runnable);
            }
            pendingTranslation.messageIds.add(message.getId());
            pendingTranslation.messageTexts.add(new Pair<>(pollText, translatedText));
            pendingTranslation.callbacks.add(callback);
            pendingTranslation.language = language;
            pendingTranslation.symbolsCount += messageSymbolsCount;
            final PendingPollTranslation pendingTranslation1 = pendingTranslation;
            final Object epoch = chatEngineEpoch;
            final Object dialogEpoch = chatDialogEpoch(dialogId);
            final long owner = getUserConfig().getClientUserId();
            pendingTranslation.runnable = new Runnable() {
                @Override public void run() {
                    synchronized (TranslateController.this) {
                        if (!takeStagedChatBatch(pendingPollTranslations, dialogId, pendingTranslation1, this)) return;
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, pendingTranslation1.language, false)) return;
                        trackInFlightChatBatch(inFlightPollTranslations, dialogId, pendingTranslation1);
                    }

                    final TLRPC.TL_messages_translateText req = new TLRPC.TL_messages_translateText();
                    req.flags |= 2;
                    for (Pair<PollText, PollText> pair : pendingTranslation1.messageTexts) {
                        final PollText src = pair.first;
                        final PollText alreadyTranslated = pair.second;
                        if (src.question != null && (alreadyTranslated == null || alreadyTranslated.question == null)) {
                            req.text.add(src.question);
                        }
                        if (src.answers.size() != (alreadyTranslated == null ? 0 : alreadyTranslated.answers.size())) {
                            for (TLRPC.PollAnswer answer : src.answers) {
                                req.text.add(answer.text);
                            }
                        }
                        if (src.solution != null && (alreadyTranslated == null || alreadyTranslated.solution == null)) {
                            req.text.add(src.solution);
                        }
                    }
                    req.to_lang = normalizeLanguage(pendingTranslation1.language);

                    final int reqId = getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
                        synchronized (TranslateController.this) {
                            if (!detachChatBatch(inFlightPollTranslations, dialogId, pendingTranslation1)) return;
                        }
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, pendingTranslation1.language, false)) return;
                        final ArrayList<Integer> ids;
                        final ArrayList<Utilities.Callback3<Integer, PollText, String>> callbacks;
                        final ArrayList<Pair<PollText, PollText>> texts;
                        synchronized (TranslateController.this) {
                            ids = pendingTranslation1.messageIds;
                            callbacks = pendingTranslation1.callbacks;
                            texts = pendingTranslation1.messageTexts;
                        }
                        if (res instanceof TLRPC.TL_messages_translateResult) {
                            final ArrayList<TLRPC.TL_textWithEntities> translated = ((TLRPC.TL_messages_translateResult) res).result;
                            final ArrayList<PollText> result = new ArrayList<>();
                            int i = 0;
                            for (Pair<PollText, PollText> pair : texts) {
                                final PollText src = pair.first;
                                final PollText alreadyTranslated = pair.second;

                                final PollText dst = new PollText();
                                if (alreadyTranslated != null && alreadyTranslated.question != null) {
                                    dst.question = alreadyTranslated.question;
                                } else if (src.question != null) {
                                    final TLRPC.TL_textWithEntities text = i >= translated.size() ? new TLRPC.TL_textWithEntities() : translated.get(i++);
                                    dst.question = TranslateAlert2.preprocess(src.question, text);
                                }
                                if (src.answers.size() != (alreadyTranslated == null ? 0 : alreadyTranslated.answers.size())) {
                                    for (TLRPC.PollAnswer answer : src.answers) {
                                        final TLRPC.TL_textWithEntities text = i >= translated.size() ? new TLRPC.TL_textWithEntities() : translated.get(i++);
                                        TLRPC.PollAnswer dstAnswer = new TLRPC.TL_pollAnswer();
                                        dstAnswer.text = text;
                                        dstAnswer.option = answer.option;
                                        dst.answers.add(dstAnswer);
                                    }
                                } else if (alreadyTranslated != null) {
                                    dst.answers = alreadyTranslated.answers;
                                }
                                if (alreadyTranslated != null && alreadyTranslated.solution != null) {
                                    dst.solution = alreadyTranslated.solution;
                                } else if (src.solution != null) {
                                    final TLRPC.TL_textWithEntities text = i >= translated.size() ? new TLRPC.TL_textWithEntities() : translated.get(i++);
                                    dst.solution = TranslateAlert2.preprocess(src.solution, text);
                                }
                                result.add(dst);
                            }
                            final int count = Math.min(callbacks.size(), result.size());
                            for (int j = 0; j < count; ++j) {
                                callbacks.get(j).run(ids.get(j), result.get(j), pendingTranslation1.language);
                            }
                        } else if (err != null && "TO_LANG_INVALID".equals(err.text)) {
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(R.string.TranslationFailedAlert2));
                            for (int i = 0; i < callbacks.size(); ++i) {
                                callbacks.get(i).run(ids.get(i), null, pendingTranslation1.language);
                            }
                        } else {
                            if (err != null && "QUOTA_EXCEEDED".equals(err.text)) {
                                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(R.string.TranslationFailedAlert1));
                            }
                            for (int i = 0; i < callbacks.size(); ++i) {
                                callbacks.get(i).run(ids.get(i), null, pendingTranslation1.language);
                            }
                        }
                    }));
                    synchronized (TranslateController.this) {
                        pendingTranslation1.reqId = reqId;
                    }
                }
            };
            AndroidUtilities.runOnUIThread(pendingTranslation.runnable, pendingTranslation.delay);
            pendingTranslation.delay /= 2;
        }
    }

    private final HashMap<Long, ArrayList<PendingRichTranslation>> pendingRichTranslations = new HashMap<>();

    private final HashMap<Long, ArrayList<PendingRichTranslation>> inFlightRichTranslations = new HashMap<>();

    private static class PendingRichTranslation extends PendingChatBatch {
        ArrayList<Utilities.Callback3<Integer, TL_iv.RichMessage, String>> callbacks = new ArrayList<>();
        String language;

        int delay = GROUPING_TRANSLATIONS_TIMEOUT;
    }

    private void pushRichMessageToTranslate(
        MessageObject message,
        String language,
        Utilities.Callback3<Integer, TL_iv.RichMessage, String> callback
    ) {
        if (message == null || message.messageOwner == null || message.getId() < 0 || callback == null) {
            return;
        }
        if (message.messageOwner.rich_message == null) {
            return;
        }

        final long dialogId = message.getDialogId();

        PendingRichTranslation pendingTranslation;
        synchronized (this) {
            if (containsChatBatch(pendingRichTranslations, dialogId, message.getId())
                    || containsChatBatch(inFlightRichTranslations, dialogId, message.getId())) return;
            ArrayList<PendingRichTranslation> dialogPendingTranslations = pendingRichTranslations.get(dialogId);
            if (dialogPendingTranslations == null) {
                pendingRichTranslations.put(dialogId, dialogPendingTranslations = new ArrayList<>());
            }

            if (dialogPendingTranslations.isEmpty()) {
                dialogPendingTranslations.add(pendingTranslation = new PendingRichTranslation());
            } else {
                pendingTranslation = dialogPendingTranslations.get(dialogPendingTranslations.size() - 1);
            }

            if (pendingTranslation.runnable != null && (pendingTranslation.messageIds.size() + 1 >= MAX_MESSAGES_PER_REQUEST)) {
                AndroidUtilities.cancelRunOnUIThread(pendingTranslation.runnable);
                AndroidUtilities.runOnUIThread(pendingTranslation.runnable); // without timeout
                dialogPendingTranslations.add(pendingTranslation = new PendingRichTranslation());
            }

            if (pendingTranslation.runnable != null) {
                AndroidUtilities.cancelRunOnUIThread(pendingTranslation.runnable);
            }
            pendingTranslation.messageIds.add(message.getId());
            pendingTranslation.callbacks.add(callback);
            pendingTranslation.language = language;
            final PendingRichTranslation pendingTranslation1 = pendingTranslation;
            final Object epoch = chatEngineEpoch;
            final Object dialogEpoch = chatDialogEpoch(dialogId);
            final long owner = getUserConfig().getClientUserId();
            pendingTranslation.runnable = new Runnable() {
                @Override public void run() {
                    synchronized (TranslateController.this) {
                        if (!takeStagedChatBatch(pendingRichTranslations, dialogId, pendingTranslation1, this)) return;
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, pendingTranslation1.language, false)) return;
                        trackInFlightChatBatch(inFlightRichTranslations, dialogId, pendingTranslation1);
                    }

                    final TLRPC.TL_messages_translateRichMessage req = new TLRPC.TL_messages_translateRichMessage();
                    req.flags |= TLObject.FLAG_0;
                    req.peer = getMessagesController().getInputPeer(dialogId);
                    req.id = pendingTranslation1.messageIds;
                    req.to_lang = normalizeLanguage(pendingTranslation1.language);

                    final int reqId = getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
                        synchronized (TranslateController.this) {
                            if (!detachChatBatch(inFlightRichTranslations, dialogId, pendingTranslation1)) return;
                        }
                        if (!chatCallbackCurrent(epoch, dialogEpoch, owner, dialogId, pendingTranslation1.language, false)) return;
                        final ArrayList<Integer> ids;
                        final ArrayList<Utilities.Callback3<Integer, TL_iv.RichMessage, String>> callbacks;
                        synchronized (TranslateController.this) {
                            ids = pendingTranslation1.messageIds;
                            callbacks = pendingTranslation1.callbacks;
                        }
                        if (res instanceof TLRPC.TL_messages_translatedRichMessage) {
                            final ArrayList<TL_iv.RichMessage> translated = ((TLRPC.TL_messages_translatedRichMessage) res).result;
                            final int count = Math.min(callbacks.size(), translated.size());
                            for (int i = 0; i < count; ++i) {
                                callbacks.get(i).run(ids.get(i), translated.get(i), pendingTranslation1.language);
                            }
                        } else if (err != null && "TO_LANG_INVALID".equals(err.text)) {
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(R.string.TranslationFailedAlert2));
                            for (int i = 0; i < callbacks.size(); ++i) {
                                callbacks.get(i).run(ids.get(i), null, pendingTranslation1.language);
                            }
                        } else {
                            if (err != null && "QUOTA_EXCEEDED".equals(err.text)) {
                                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(R.string.TranslationFailedAlert1));
                            }
                            for (int i = 0; i < callbacks.size(); ++i) {
                                callbacks.get(i).run(ids.get(i), null, pendingTranslation1.language);
                            }
                        }
                    }));
                    synchronized (TranslateController.this) {
                        pendingTranslation1.reqId = reqId;
                    }
                }
            };
            AndroidUtilities.runOnUIThread(pendingTranslation.runnable, pendingTranslation.delay);
            pendingTranslation.delay /= 2;
        }
    }

    private synchronized boolean hasStagedOrLegacyChatWork(MessageObject message) {
        if (message == null || message.messageOwner == null || !isTranslatingDialog(message.getDialogId())) return false;
        final long dialogId = message.getDialogId();
        final int id = message.getId();
        if (message.type == MessageObject.TYPE_ARTICLE) {
            return containsChatBatch(pendingRichTranslations, dialogId, id)
                    || containsChatBatch(inFlightRichTranslations, dialogId, id);
        }
        if (MessageObject.getMedia(message) instanceof TLRPC.TL_messageMediaPoll) {
            return containsChatBatch(pendingPollTranslations, dialogId, id)
                    || containsChatBatch(inFlightPollTranslations, dialogId, id);
        }
        if (message.messageOwner.voiceTranscriptionOpen && message.messageOwner.voiceTranscriptionFinal) {
            return containsChatBatch(pendingTranscriptionsTranslations, dialogId, id);
        }
        return containsChatBatch(pendingTranslations, dialogId, id);
    }

    public boolean isTranslating(MessageObject messageObject) {
        if (inlineTranslations != null && inlineTranslations.isLoading(messageObject)) return true;
        if (messageObject != null && officialTextRequests != null && officialTextRequests.contains(messageObject.getDialogId(), messageObject.getId())) return true;
        if (messageObject != null && localChatQueue != null && localChatQueue.contains(messageObject.getDialogId(), messageObject.getId())) return true;
        if (messageObject != null && messageObject.messageOwner != null && messageObject.messageOwner.summarizedOpen)
            return loadingSummarizations.contains(Objects.hash(messageObject.getDialogId(), messageObject.getId(), isTranslatingDialog(messageObject.getDialogId()) ? 1 : 0));
        return hasStagedOrLegacyChatWork(messageObject);
    }

    public boolean isTranslating(MessageObject messageObject, MessageObject.GroupedMessages group) {
        if (messageObject == null || !isTranslatingDialog(messageObject.getDialogId())) return false;
        if (officialTextRequests != null && officialTextRequests.contains(messageObject.getDialogId(), messageObject.getId())) return true;
        if (localChatQueue != null && localChatQueue.contains(messageObject.getDialogId(), messageObject.getId())) return true;
        if (hasStagedOrLegacyChatWork(messageObject)) return true;
        if (group != null) {
            for (MessageObject item : group.messages) {
                if (hasStagedOrLegacyChatWork(item)
                        || officialTextRequests != null && officialTextRequests.contains(item.getDialogId(), item.getId())
                        || localChatQueue != null && localChatQueue.contains(item.getDialogId(), item.getId())) return true;
            }
        }
        return false;
    }

    public void cancelAllTranslations() {
        if (inlineTranslations != null) inlineTranslations.clear();
        if (officialTextRequests != null) officialTextRequests.cancelAll();
        if (localChatQueue != null) localChatQueue.cancelAll();
        synchronized (this) {
            cancelAllChatBatches(pendingTranslations);
            cancelAllChatBatches(pendingTranscriptionsTranslations);
            cancelAllChatBatches(pendingPollTranslations);
            cancelAllChatBatches(pendingRichTranslations);
            cancelAllChatBatches(inFlightPollTranslations);
            cancelAllChatBatches(inFlightRichTranslations);
        }
    }

    public void cancelTranslations(long dialogId) {
        invalidateChatDialogEpoch(dialogId);
        if (officialTextRequests != null) officialTextRequests.cancel(dialogId);
        if (inlineTranslations != null) inlineTranslations.cancel(dialogId);
        if (localChatQueue != null) localChatQueue.cancel(dialogId);
        synchronized (this) {
            cancelChatBatches(pendingTranslations, dialogId);
            cancelChatBatches(pendingTranscriptionsTranslations, dialogId);
            cancelChatBatches(pendingPollTranslations, dialogId);
            cancelChatBatches(pendingRichTranslations, dialogId);
            cancelChatBatches(inFlightPollTranslations, dialogId);
            cancelChatBatches(inFlightRichTranslations, dialogId);
        }
    }

    private void keepReplyMessage(MessageObject messageObject) {
        if (messageObject == null) {
            return;
        }
        HashMap<Integer, MessageObject> map = keptReplyMessageObjects.get(messageObject.getDialogId());
        if (map == null) {
            keptReplyMessageObjects.put(messageObject.getDialogId(), map = new HashMap<>());
        }
        map.put(messageObject.getId(), messageObject);
    }

    public MessageObject findReplyMessageObject(MessageObject original) {
        if (original == null || original.messageOwner == null) return null;
        final long dialogId = original.getDialogId();
        final int messageId = original.getId();
        final String target = getDialogTranslateTo(dialogId);
        MessageObject localReply = RovegramLocalReplyCache.get(currentAccount, getUserConfig().getClientUserId(), dialogId, messageId);
        if (isMatchingChatReply(original, localReply, target)) return localReply;
        if (useLocalChatTranslation()) return null;
        HashMap<Integer, MessageObject> map = keptReplyMessageObjects.get(dialogId);
        MessageObject officialReply = map == null ? null : map.get(messageId);
        return isMatchingChatReply(original, officialReply, target) ? officialReply : null;
    }

    private boolean isMatchingChatReply(MessageObject original, MessageObject cached, String target) {
        return cached != null && cached.messageOwner != null && cached.getDialogId() == original.getDialogId()
                && cached.getId() == original.getId()
                && TextUtils.equals(original.messageOwner.message, cached.messageOwner.message)
                && !(original.messageOwner.voiceTranscriptionOpen && original.messageOwner.voiceTranscriptionFinal)
                && hasCurrentChatTranslation(cached, target);
    }

    private void clearAllKeptReplyMessages(long dialogId) {
        keptReplyMessageObjects.remove(dialogId);
    }

    private boolean isLanguageRestricted(String lng) {
        if (getUserConfig().isPremium() || useLocalChatTranslation()) {
            return RestrictedLanguagesSelectActivity.getRestrictedLanguages().contains(lng);
        }
        try {
            return TextUtils.equals(LocaleController.getInstance().getCurrentLocaleInfo().pluralLangCode, lng);
        } catch (Exception ignore) {
            return false;
        }
    }

    private void loadTranslatingDialogsCached() {
        String translatingDialogsCache = messagesController.getMainSettings().getString("translating_dialog_languages2", null);
        if (translatingDialogsCache == null) {
            return;
        }
        String[] dialogs = translatingDialogsCache.split(";");

        for (int i = 0; i < dialogs.length; ++i) {
            String[] keyval = dialogs[i].split("=");
            if (keyval.length < 2) {
                continue;
            }
            long did = Long.parseLong(keyval[0]);
            String[] langs = keyval[1].split(">");
            if (langs.length != 2) {
                continue;
            }
            String from = langs[0], to = langs[1];
            boolean disabled = false;
            if (to.length() > 0 && to.charAt(to.length() - 1) == '!') {
                disabled = true;
                to = to.substring(0, to.length() - 1);
            }
            if ("null".equals(from)) from = null;
            if ("null".equals(to)) to = null;
            if (from != null) {
                detectedDialogLanguage.put(did, from);
                if (!isLanguageRestricted(from)) {
                    translatingDialogs.put(did, !disabled);
                    translatableDialogs.add(did);
                }
            }
            // Retain an explicit target even if the source language had not been detected yet.
            if (to != null) {
                translateDialogLanguage.put(did, to);
            }
        }

        Set<String> hidden = messagesController.getMainSettings().getStringSet("hidden_translation_at", null);
        if (hidden != null) {
            Iterator<String> i = hidden.iterator();
            while (i.hasNext()) {
                try {
                    hideTranslateDialogs.add(Long.parseLong(i.next()));
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        }
    }

    private void saveTranslatingDialogsCache() {
        StringBuilder langset = new StringBuilder();

        boolean first = true;
        for (int i = 0; i < translatingDialogs.size(); ++i) {
            try {
                final long did = translatingDialogs.keyAt(i);
                if (!first) {
                    langset.append(";");
                }
                if (first) {
                    first = false;
                }
                String lang = detectedDialogLanguage.get(did);
                if (lang == null) {
                    lang = "null";
                }
                String tolang = getDialogTranslateTo(did);
                if (tolang == null) {
                    tolang = "null";
                }
                langset.append(did).append("=").append(lang).append(">").append(tolang);
                if (!translatingDialogs.valueAt(i) && !hasDeferredChatRestart(did)) {
                    langset.append("!");
                }
            } catch (Exception e) {}
        }

        Set<String> hidden = new HashSet<>();
        Iterator<Long> i = hideTranslateDialogs.iterator();
        while (i.hasNext()) {
            try {
                hidden.add("" + i.next());
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        MessagesController.getMainSettings(currentAccount).edit().putString("translating_dialog_languages2", langset.toString()).putStringSet("hidden_translation_at", hidden).apply();
    }

    private void resetTranslatingDialogsCache() {
        MessagesController.getMainSettings(currentAccount).edit().remove("translating_dialog_languages2").remove("hidden_translation_at").apply();
    }

    private final HashSet<StoryKey> detectingStories = new HashSet<>();
    private final HashSet<StoryKey> translatingStories = new HashSet<>();

    // ensure dialogId in storyItem is valid
    public void detectStoryLanguage(TL_stories.StoryItem storyItem) {
        if (storyItem == null || storyItem.detectedLng != null || storyItem.caption == null || storyItem.caption.length() == 0 || !LanguageDetector.hasSupport()) {
            return;
        }

        final StoryKey key = new StoryKey(storyItem);
        if (detectingStories.contains(key)) {
            return;
        }
        detectingStories.add(key);

        LanguageDetector.detectLanguage(storyItem.caption, lng -> AndroidUtilities.runOnUIThread(() -> {
            storyItem.detectedLng = lng;
            getMessagesController().getStoriesController().getStoriesStorage().putStoryInternal(storyItem.dialogId, storyItem);
            detectingStories.remove(key);
        }), err -> AndroidUtilities.runOnUIThread(() -> {
            storyItem.detectedLng = UNKNOWN_LANGUAGE;
            getMessagesController().getStoriesController().getStoriesStorage().putStoryInternal(storyItem.dialogId, storyItem);
            detectingStories.remove(key);
        }));
    }

    public boolean canTranslateStory(TL_stories.StoryItem storyItem) {
        return storyItem != null && !TextUtils.isEmpty(storyItem.caption) && !Emoji.fullyConsistsOfEmojis(storyItem.caption) && (
            storyItem.detectedLng == null && storyItem.translatedText != null && TextUtils.equals(storyItem.translatedLng, TranslateAlert2.getToLanguage()) ||
            storyItem.detectedLng != null && !isLanguageRestricted(storyItem.detectedLng)
        );
    }

    public void translateStory(TL_stories.StoryItem storyItem, Runnable done) {
        if (storyItem == null) {
            return;
        }

        final StoryKey key = new StoryKey(storyItem);

        String toLang = TranslateAlert2.getToLanguage();

        if (storyItem.translatedText != null && TextUtils.equals(storyItem.translatedLng, toLang)) {
            if (done != null) {
                done.run();
            }
            return;
        }
        if (translatingStories.contains(key)) {
            if (done != null) {
                done.run();
            }
            return;
        }

        translatingStories.add(key);

        final TLRPC.TL_messages_translateText req = new TLRPC.TL_messages_translateText();
        req.flags |= 2;
        final TLRPC.TL_textWithEntities text = new TLRPC.TL_textWithEntities();
        text.text = storyItem.caption;
        text.entities = storyItem.entities;
        req.text.add(text);
        req.to_lang = normalizeLanguage(toLang);
        getConnectionsManager().sendRequest(req, (res, err) -> {
            if (res instanceof TLRPC.TL_messages_translateResult) {
                ArrayList<TLRPC.TL_textWithEntities> result = ((TLRPC.TL_messages_translateResult) res).result;
                if (result.size() <= 0) {
                    AndroidUtilities.runOnUIThread(() -> {
                        storyItem.translatedLng = toLang;
                        storyItem.translatedText = null;
                        getMessagesController().getStoriesController().getStoriesStorage().putStoryInternal(storyItem.dialogId, storyItem);
                        translatingStories.remove(key);
                        if (done != null) {
                            done.run();
                        }
                    });
                    return;
                }
                final TLRPC.TL_textWithEntities textWithEntities = result.get(0);
                AndroidUtilities.runOnUIThread(() -> {
                    storyItem.translatedLng = toLang;
                    storyItem.translatedText = TranslateAlert2.preprocess(text, textWithEntities);
                    getMessagesController().getStoriesController().getStoriesStorage().putStoryInternal(storyItem.dialogId, storyItem);
                    translatingStories.remove(key);
                    if (done != null) {
                        done.run();
                    }
                });
            } else {
                AndroidUtilities.runOnUIThread(() -> {
                    storyItem.translatedLng = toLang;
                    storyItem.translatedText = null;
                    getMessagesController().getStoriesController().getStoriesStorage().putStoryInternal(storyItem.dialogId, storyItem);
                    translatingStories.remove(key);
                    if (done != null) {
                        done.run();
                    }
                });
            }
        });
    }

    public boolean isTranslatingStory(TL_stories.StoryItem storyItem) {
        if (storyItem == null) {
            return false;
        }
        return translatingStories.contains(new StoryKey(storyItem));
    }

    private static class StoryKey {
        public long dialogId;
        public int storyId;

        public StoryKey(TL_stories.StoryItem storyItem) {
            dialogId = storyItem.dialogId;
            storyId = storyItem.id;
        }
    }

    private final HashSet<MessageKey> detectingPhotos = new HashSet<>();
    private final HashSet<MessageKey> translatingPhotos = new HashSet<>();

    public void detectPhotoLanguage(MessageObject messageObject, Utilities.Callback<String> done) {
        if (messageObject == null || messageObject.messageOwner == null || !LanguageDetector.hasSupport() || TextUtils.isEmpty(messageObject.messageOwner.message)) {
            return;
        }
        if (!TextUtils.isEmpty(messageObject.messageOwner.originalLanguage)) {
            if (done != null) {
                done.run(messageObject.messageOwner.originalLanguage);
            }
            return;
        }

        MessageKey key = new MessageKey(messageObject);
        if (detectingPhotos.contains(key)) {
            return;
        }
        detectingPhotos.add(key);

        LanguageDetector.detectLanguage(messageObject.messageOwner.message, lng -> AndroidUtilities.runOnUIThread(() -> {
            messageObject.messageOwner.originalLanguage = lng;
            getMessagesStorage().updateMessageCustomParams(key.dialogId, messageObject.messageOwner);
            detectingPhotos.remove(key);
            if (done != null) {
                done.run(lng);
            }
        }), err -> AndroidUtilities.runOnUIThread(() -> {
            messageObject.messageOwner.originalLanguage = UNKNOWN_LANGUAGE;
            getMessagesStorage().updateMessageCustomParams(key.dialogId, messageObject.messageOwner);
            detectingPhotos.remove(key);
            if (done != null) {
                done.run(UNKNOWN_LANGUAGE);
            }
        }));
    }

    public boolean canTranslatePhoto(MessageObject messageObject, String detectedLanguage) {
        if (messageObject != null && messageObject.messageOwner != null && messageObject.messageOwner.originalLanguage != null) {
            detectedLanguage = messageObject.messageOwner.originalLanguage;
        }
        return messageObject != null && messageObject.messageOwner != null && !TextUtils.isEmpty(messageObject.messageOwner.message) && (
            detectedLanguage == null && messageObject.messageOwner.translatedText != null && TextUtils.equals(messageObject.messageOwner.translatedToLanguage, TranslateAlert2.getToLanguage()) ||
            detectedLanguage != null && !isLanguageRestricted(messageObject.messageOwner.originalLanguage)
        ) && !messageObject.translated;
    }

    public void translatePhoto(MessageObject messageObject, Runnable done) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }

        final MessageKey key = new MessageKey(messageObject);

        String toLang = TranslateAlert2.getToLanguage();

        if (messageObject.messageOwner.translatedText != null && TextUtils.equals(messageObject.messageOwner.translatedToLanguage, toLang)) {
            if (done != null) {
                done.run();
            }
            return;
        }
        if (translatingPhotos.contains(key)) {
            if (done != null) {
                done.run();
            }
            return;
        }

        translatingPhotos.add(key);

        final TLRPC.TL_messages_translateText req = new TLRPC.TL_messages_translateText();
        req.flags |= 2;
        final TLRPC.TL_textWithEntities text = new TLRPC.TL_textWithEntities();
        text.text = messageObject.messageOwner.message;
        text.entities = messageObject.messageOwner.entities;
        if (text.entities == null) {
            text.entities = new ArrayList<>();
        }
        req.text.add(text);
        req.to_lang = normalizeLanguage(toLang);
        final long start = System.currentTimeMillis();
        getConnectionsManager().sendRequest(req, (res, err) -> {
            if (res instanceof TLRPC.TL_messages_translateResult) {
                ArrayList<TLRPC.TL_textWithEntities> result = ((TLRPC.TL_messages_translateResult) res).result;
                if (result.size() <= 0) {
                    AndroidUtilities.runOnUIThread(() -> {
                        messageObject.messageOwner.translatedToLanguage = toLang;
                        messageObject.messageOwner.translatedText = null;
                        getMessagesStorage().updateMessageCustomParams(key.dialogId, messageObject.messageOwner);
                        translatingPhotos.remove(key);
                        if (done != null) {
                            AndroidUtilities.runOnUIThread(done, Math.max(0, 400L - (System.currentTimeMillis() - start)));
                        }
                    });
                    return;
                }
                final TLRPC.TL_textWithEntities textWithEntities = result.get(0);
                AndroidUtilities.runOnUIThread(() -> {
                    messageObject.messageOwner.translatedToLanguage = toLang;
                    messageObject.messageOwner.translatedText = TranslateAlert2.preprocess(text, textWithEntities);
                    getMessagesStorage().updateMessageCustomParams(key.dialogId, messageObject.messageOwner);
                    translatingPhotos.remove(key);
                    if (done != null) {
                        AndroidUtilities.runOnUIThread(done, Math.max(0, 400L - (System.currentTimeMillis() - start)));
                    }
                });
            } else {
                AndroidUtilities.runOnUIThread(() -> {
                    messageObject.messageOwner.translatedToLanguage = toLang;
                    messageObject.messageOwner.translatedText = null;
                    getMessagesStorage().updateMessageCustomParams(key.dialogId, messageObject.messageOwner);
                    translatingPhotos.remove(key);
                    if (done != null) {
                        AndroidUtilities.runOnUIThread(done, Math.max(0, 400L - (System.currentTimeMillis() - start)));
                    }
                });
            }
        });
    }

    public static String normalizeLanguage(String lng) {
        if (lng == null) return null;
        if (lng.contains("_")) {
            final String[] parts = lng.split("_", 2);
            return parts[0].toLowerCase() + "-" + parts[1].toUpperCase();
        } else if (lng.contains("-")) {
            final String[] parts = lng.split("-", 2);
            return parts[0].toLowerCase() + "-" + parts[1].toUpperCase();
        }
        return lng;
    }

    private static class MessageKey {
        public long dialogId;
        public int id;

        public MessageKey(MessageObject msg) {
            dialogId = msg.getDialogId();
            id = msg.getId();
        }
    }

    public static class PollText extends TLObject {
        public static final int constructor = 0x24953ab8;

        public TLRPC.TL_textWithEntities question;
        public ArrayList<TLRPC.PollAnswer> answers = new ArrayList<>();
        public TLRPC.TL_textWithEntities solution;

        public static PollText TLdeserialize(InputSerializedData stream, int constructor, boolean exception) {
            final PollText result = PollText.constructor != constructor ? null : new PollText();
            return TLdeserialize(PollText.class, result, stream, constructor, exception);
        }

        @Override
        public void readParams(InputSerializedData stream, boolean exception) {
            int flags = stream.readInt32(exception);
            if ((flags & 1) != 0) {
                question = TLRPC.TL_textWithEntities.TLdeserialize(stream, stream.readInt32(exception), exception);
            }
            if ((flags & 2) != 0) {
                answers = Vector.deserialize(stream, TLRPC.PollAnswer::TLdeserialize, exception);
            }
            if ((flags & 4) != 0) {
                solution = TLRPC.TL_textWithEntities.TLdeserialize(stream, stream.readInt32(exception), exception);
            }
        }

        @Override
        public void serializeToStream(OutputSerializedData stream) {
            stream.writeInt32(constructor);
            int flags = 0;
            if (question != null) {
                flags |= 1;
            }
            if (answers != null && !answers.isEmpty()) {
                flags |= 2;
            }
            if (solution != null) {
                flags |= 4;
            }
            stream.writeInt32(flags);
            if ((flags & 1) != 0) {
                question.serializeToStream(stream);
            }
            if ((flags & 2) != 0) {
                Vector.serialize(stream, answers);
            }
            if ((flags & 4) != 0) {
                solution.serializeToStream(stream);
            }
        }

        public int length() {
            int length = 0;
            if (question != null) {
                length += question.text.length();
            }
            for (int i = 0; i < answers.size(); ++i) {
                length += answers.get(i).text.text.length();
            }
            if (solution != null) {
                length += solution.text.length();
            }
            return length;
        }


        public static PollText fromMessage(MessageObject messageObject) {
            final TLRPC.MessageMedia media = MessageObject.getMedia(messageObject);
            if (media instanceof TLRPC.TL_messageMediaPoll) {
                return PollText.fromPoll((TLRPC.TL_messageMediaPoll) media);
            }
            return null;
        }

        public static PollText fromPoll(TLRPC.TL_messageMediaPoll mediaPoll) {
            final TLRPC.Poll poll = mediaPoll.poll;
            final PollText pollText = new PollText();
            pollText.question = poll.question;
            for (int i = 0; i < poll.answers.size(); ++i) {
                TLRPC.PollAnswer answer = poll.answers.get(i);
                TLRPC.TL_pollAnswer answerText = new TLRPC.TL_pollAnswer();
                answerText.text = answer.text;
                answerText.option = answer.option;
                pollText.answers.add(answerText);
            }
            if (mediaPoll.results != null && !TextUtils.isEmpty(mediaPoll.results.solution)) {
                pollText.solution = new TLRPC.TL_textWithEntities();
                pollText.solution.text = mediaPoll.results.solution;
                pollText.solution.entities = mediaPoll.results.solution_entities;
            }
            return pollText;
        }

        public static boolean isFullyTranslated(MessageObject messageObject, PollText b) {
            final TLRPC.MessageMedia media = MessageObject.getMedia(messageObject);
            final TLRPC.TL_messageMediaPoll poll;
            if (media instanceof TLRPC.TL_messageMediaPoll) {
                poll = (TLRPC.TL_messageMediaPoll) media;
            } else {
                return true;
            }
            if (poll.poll == null) {
                return true;
            }

            if ((poll.poll.question != null) != (b.question != null)) return false;
            if ((poll.results != null && poll.results.solution != null) != (b.solution != null)) return false;

            if (poll.poll.answers.size() != b.answers.size()) return false;

            return true;
        }
    }

//    private static DispatchQueue checkProgressQueue;
//    public static Runnable trackDownloadingProgress(String lng, Utilities.Callback<Float> onProgress) {
//        TranslateRemoteModel model = new TranslateRemoteModel.Builder(lng).build();
//        boolean[] loading = new boolean[1];
//        loading[0] = true;
//        Runnable[] checkProgress = new Runnable[1];
//        tryGetModelDownloadId(model, 0, downloadId -> {
//            if (!loading[0] || downloadId == null) {
//                return;
//            }
//            if (checkProgressQueue == null) {
//                checkProgressQueue = new DispatchQueue("translationModelsProgressCheck");
//            }
//
//            DownloadManager downloadManager = (DownloadManager) ApplicationLoader.applicationContext.getSystemService(Context.DOWNLOAD_SERVICE);
//            DownloadManager.Query query = new DownloadManager.Query();
//            query.setFilterById(downloadId);
//            (checkProgress[0] = () -> {
//                try {
//                    Cursor cursor = downloadManager.query(query);
//                    if (cursor.moveToFirst()) {
//                        int sizeIndex = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);
//                        int downloadedIndex = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR);
//                        long size = cursor.getInt(sizeIndex);
//                        long downloaded = cursor.getInt(downloadedIndex);
//                        if (size != -1) {
//                            AndroidUtilities.runOnUIThread(() -> {
//                                onProgress.run((float) downloaded / size);
//                            });
//                        }
//                    }
//                    cursor.close();
//                    if (checkProgress[0] != null) {
//                        checkProgressQueue.postRunnable(checkProgress[0], 120);
//                    }
//                } catch (Exception e) {
//                }
//            }).run();
//        });
//        return () -> {
//            loading[0] = false;
//        };
//    }

//    private static void tryGetModelDownloadId(TranslateRemoteModel model, int tried, Utilities.Callback<Long> onDownloadId) {
//        if (onDownloadId == null || tried >= 5) {
//            return;
//        }
//        try {
//            Long downloadId = SharedPrefManager.getInstance(MlKitContext.getInstance()).getDownloadingModelId(model);
//            if (downloadId != null) {
//                onDownloadId.run(downloadId);
//                return;
//            }
//        } catch (Exception e) {
//        }
//        AndroidUtilities.runOnUIThread(
//            () -> tryGetModelDownloadId(model, tried + 1, onDownloadId),
//            25
//        );
//    }
//
//    private final ArrayList<String> downloadingModels = new ArrayList<>();
//    private final ArrayList<Float> downloadingModelsPercent = new ArrayList<>();
//    private final ArrayList<Runnable> cancelTrackingDownloadingModels = new ArrayList<>();
//
//    private Bulletin downloadingModelsBulletin;
//    private BaseFragment bulletinFragment;
//
//    private void checkModelInstalled(String lng, Runnable done) {
//        RemoteModelManager.getInstance()
//            .isModelDownloaded(new TranslateRemoteModel.Builder(lng).build())
//            .addOnSuccessListener(downloaded -> {
//                if (!downloaded) {
//                    trackModelDownloading(lng);
//                }
//                AndroidUtilities.runOnUIThread(done);
//            })
//            .addOnFailureListener(e -> {
//                AndroidUtilities.runOnUIThread(done);
//            });
//    }
//
//    private void trackModelDownloading(String lng) {
//        final int index = downloadingModels.indexOf(lng);
//        if (index >= 0) return;
//
//        downloadingModels.add(lng);
//        downloadingModelsPercent.add(0.0f);
//        cancelTrackingDownloadingModels.add(trackDownloadingProgress(lng, percent -> {
//            final int index2 = downloadingModels.indexOf(lng);
//            if (index2 >= 0) {
//                downloadingModelsPercent.set(index2, percent);
//                updateDownloadingModelsBulletin();
//            }
//        }));
//    }
//
//    private void forceModelInstalled(String lng) {
//        final int index = downloadingModels.indexOf(lng);
//        if (index < 0) return;
//
//        downloadingModels.remove(index);
//        downloadingModelsPercent.remove(index);
//        cancelTrackingDownloadingModels.remove(index).run();
//
//        updateDownloadingModelsBulletin();
//    }
//
//    public void clearDownloadingModels() {
//        if (downloadingModels.isEmpty()) return;
//
//        for (int i = 0; i < cancelTrackingDownloadingModels.size(); ++i) {
//            cancelTrackingDownloadingModels.get(i).run();
//        }
//        downloadingModels.clear();
//        downloadingModelsPercent.clear();
//
//        updateDownloadingModelsBulletin();
//    }
//
//    private void updateDownloadingModelsBulletin() {
//        final BaseFragment lastFragment = LaunchActivity.getSafeLastFragment();
//        if (!(lastFragment instanceof ChatActivity) || downloadingModels.isEmpty()) {
//            if (downloadingModelsBulletin != null) {
//                downloadingModelsBulletin.hide();
//            }
//            downloadingModelsBulletin = null;
//            bulletinFragment = null;
//            return;
//        }
//
//        float total = 0.0f;
//        for (int i = 0; i < downloadingModelsPercent.size(); ++i) {
//            total += downloadingModelsPercent.get(i);
//        }
//
//        final ChatActivity chatActivity = ((ChatActivity) lastFragment);
//        if (downloadingModelsBulletin != null && chatActivity != bulletinFragment) {
//            downloadingModelsBulletin.hide();
//            downloadingModelsBulletin = null;
//            bulletinFragment = null;
//        }
//
//        if (!isTranslatingDialog(chatActivity.getDialogId())) {
//            if (downloadingModelsBulletin != null) {
//                downloadingModelsBulletin.hide();
//            }
//            downloadingModelsBulletin = null;
//            bulletinFragment = null;
//            return;
//        }
//
//        final ArrayList<String> languages = new ArrayList<>();
//        for (int i = 0; i < downloadingModels.size(); ++i) {
//            languages.add(TranslateAlert2.languageName(downloadingModels.get(i)));
//        }
//
//        final String title = LocaleController.getString(R.string.DownloadingTranslationModelsTitle);
//        final String subtitle = LocaleController.formatPluralString(
//            "DownloadingTranslationModelsText",
//            languages.size(),
//            languages.size() == 2 ?
//                LocaleController.formatString(R.string.DownloadingTranslationModelsTextAnd, languages.get(0), languages.get(1)) :
//                TextUtils.join(", ", languages)
//        );
//        final float percent = !downloadingModelsPercent.isEmpty() ? total / downloadingModelsPercent.size() : 1.0f;
//
//        if (downloadingModelsBulletin == null) {
//            final Bulletin.ProgressTwoLineAnimatedTitleLottieLayout layout = new Bulletin.ProgressTwoLineAnimatedTitleLottieLayout(chatActivity.getContext(), chatActivity.getResourceProvider());
//            layout.setAnimation(R.raw.msg_translate, 36, 36);
//            downloadingModelsBulletin =
//                BulletinFactory.of(bulletinFragment = chatActivity)
//                    .create(layout, Bulletin.DURATION_LONG);
//            downloadingModelsBulletin.setCanHide(false);
//            downloadingModelsBulletin.setCanHideOnShow = false;
//            downloadingModelsBulletin.show(true);
//        }
//
//        final Bulletin.ProgressTwoLineAnimatedTitleLottieLayout layout = (Bulletin.ProgressTwoLineAnimatedTitleLottieLayout) downloadingModelsBulletin.getLayout();
//        layout.titleTextView.setText(title);
//        layout.subtitleTextView.setText(subtitle);
//        layout.setProgress(percent);
//    }
}
