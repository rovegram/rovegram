package org.telegram.messenger;

import static org.telegram.messenger.RovegramChatJobPolicy.BATCH;
import static org.telegram.messenger.RovegramChatJobPolicy.MAX_CANDIDATES;
import static org.telegram.messenger.RovegramChatJobPolicy.MAX_EXPORT_BYTES;
import static org.telegram.messenger.RovegramChatJobPolicy.MEDIA;
import static org.telegram.messenger.RovegramChatJobPolicy.OTHER;
import static org.telegram.messenger.RovegramChatJobPolicy.PAGE;
import static org.telegram.messenger.RovegramChatJobPolicy.POLL;
import static org.telegram.messenger.RovegramChatJobPolicy.REACTIONS;
import static org.telegram.messenger.RovegramChatJobPolicy.State;
import static org.telegram.messenger.RovegramChatJobPolicy.TEXT;
import static org.telegram.messenger.RovegramChatJobPolicy.cooldown;
import static org.telegram.messenger.RovegramChatJobPolicy.escape;
import static org.telegram.messenger.RovegramChatJobPolicy.inRange;
import static org.telegram.messenger.RovegramChatJobPolicy.running;
import static org.telegram.messenger.RovegramChatJobPolicy.terminal;

import android.content.SharedPreferences;
import android.net.Uri;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import org.json.JSONObject;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

/**
 * A single account/owner-bound foreground task. Persisted checkpoints never auto-resume deletion.
 * Main-thread state and requests; disk/file-provider IO runs on a dedicated DispatchQueue.
 * The server acknowledgement is the source of truth for completed deletes, not local UI removal.
 */
public final class RovegramChatJob {
    public interface Listener {
        void changed();
    }
    private static RovegramChatJob current;
    private static final DispatchQueue io = new DispatchQueue((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "-chat-task-io"));
    private static final ArrayList<Listener> listeners = new ArrayList<>();
    public final int account;
    public final long owner, dialog, token;
    public final String title;
    public final boolean export;
    public final int mask, from, to;
    public final String format, destination;
    public State state;
    public int scanned, total, done, failed, offset, snapshot, cursor;
    public long cooldownUntil;
    public String error = "";
    private int request, attempts;
    private volatile int generation;
    private long committedBytes, deleteReadOffset;
    private boolean started;
    private State resumeState;
    private Runnable timer, watchdog;
    private final File spool;
    private final File output;

    private static SharedPreferences prefs() {
        return MessagesController.getGlobalMainSettings();
    }

    private MessagesController mc() {
        return MessagesController.getInstance(account);
    }

    private ConnectionsManager cm() {
        return ConnectionsManager.getInstance(account);
    }

    private boolean ownerValid() {
        return UserConfig.getInstance(account).isClientActivated() &&
                owner == UserConfig.getInstance(account).getClientUserId();
    }

    private boolean allowed() {
        return ownerValid() && (!export || canExport(account, dialog));
    }

    public static boolean canExport(int account, long dialog) {
        if (dialog == 0 || DialogObject.isEncryptedDialog(dialog))
            return false;
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat chat = dialog < 0 ? mc.getChat(-dialog) : null;
        TLRPC.User user = dialog > 0 ? mc.getUser(dialog) : null;
        return (dialog < 0 ? chat != null : user != null) && !mc.isPeerNoForwards(dialog);
    }

    public static boolean supported(long dialog) {
        return dialog != 0 && !DialogObject.isEncryptedDialog(dialog);
    }

    private RovegramChatJob(int account, long dialog, String title, boolean export, int mask, int from, int to,
                          String format, String destination, long token, long owner) {
        this.account = account;
        this.dialog = dialog;
        this.title = title;
        this.export = export;
        this.mask = mask;
        this.from = from;
        this.to = to;
        this.format = format;
        this.destination = destination;
        this.token = token;
        this.owner = owner;
        this.state = export ? State.EXPORTING : State.SCANNING;
        File directory = new File(ApplicationLoader.applicationContext.getFilesDir(), (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "-chat-task"));
        if (!directory.isDirectory())
            directory.mkdirs();
        spool = new File(directory, "candidates-" + token);
        output = new File(directory, "export-" + token);
    }

    public static synchronized RovegramChatJob get(int account) {
        if (current == null) {
            String data = prefs().getString((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_chat_task"), null);
            if (data != null)
                try {
                    JSONObject j = new JSONObject(data);
                    if (j.optLong("schema", 1) != 1)
                        throw new IllegalArgumentException("Unsupported chat checkpoint schema");
                    int savedAccount = j.getInt("account");
                    current = new RovegramChatJob(savedAccount, j.getLong("dialog"), j.getString("title"),
                                                j.getBoolean("export"), j.getInt("mask"), j.getInt("from"),
                                                j.getInt("to"), j.getString("format"), j.getString("destination"),
                                                j.getLong("token"), j.getLong("owner"));
                    current.offset = j.getInt("offset");
                    current.snapshot = j.getInt("snapshot");
                    current.scanned = j.getInt("scanned");
                    current.total = j.getInt("total");
                    current.cursor = j.getInt("cursor");
                    current.done = j.getInt("done");
                    current.failed = j.getInt("failed");
                    current.cooldownUntil = j.optLong("cooldownUntil");
                    current.committedBytes = j.optLong("committedBytes");
                    current.deleteReadOffset = j.optLong("deleteReadOffset");
                    current.resumeState = State.valueOf(j.getString("resumeState"));
                    State saved = State.valueOf(j.getString("state"));
                    current.state = terminal(saved) ? saved : State.PAUSED;
                    current.error = terminal(saved) ? j.optString("error")
                                                    : LocaleController.getString(R.string.RovegramJobInterrupted);
                } catch (Exception e) {
                    // Retain the original bytes; an unknown format must never resume a destructive task.
                    prefs().edit().putString((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_chat_task_recovery"), data).remove((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_chat_task")).commit();
                    FileLog.e(new IllegalStateException("Unreadable chat checkpoint retained for recovery"));
                    current = null;
                }
        }
        if (current != null && !current.ownerValid()) {
            current.cancel();
            current = null;
            prefs().edit().remove((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_chat_task")).apply();
        }
        return current != null && current.account == account ? current : null;
    }

    public static void listen(Listener listener) {
        if (!listeners.contains(listener))
            listeners.add(listener);
    }

    public static void unlisten(Listener listener) {
        listeners.remove(listener);
    }

    private void changed() {
        try {
            JSONObject j = new JSONObject();
            j.put("schema", 1);
            j.put("account", account);
            j.put("owner", owner);
            j.put("dialog", dialog);
            j.put("title", title);
            j.put("export", export);
            j.put("mask", mask);
            j.put("from", from);
            j.put("to", to);
            j.put("format", format);
            j.put("destination", destination);
            j.put("token", token);
            j.put("state", state.name());
            j.put("committedBytes", committedBytes);
            j.put("deleteReadOffset", deleteReadOffset);
            j.put("resumeState", (resumeState == null ? state : resumeState).name());
            j.put("offset", offset);
            j.put("snapshot", snapshot);
            j.put("scanned", scanned);
            j.put("total", total);
            j.put("cursor", cursor);
            j.put("done", done);
            j.put("failed", failed);
            j.put("error", error);
            j.put("cooldownUntil", cooldownUntil);
            prefs().edit().putString((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_chat_task"), j.toString()).commit();
        } catch (Exception e) {
            FileLog.e(e);
        }
        for (Listener l : new ArrayList<>(listeners))
            l.changed();
        RovegramChatTaskService.refresh();
    }

    public static RovegramChatJob create(int account, long dialog, String title, boolean export, int mask, int from,
                                       int to, String format, String destination) {
        get(account); // load any persisted account checkpoint before admitting another task
        if (current == null && prefs().contains((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_chat_task"))) {
            // Another account has an interrupted task. Do not silently overwrite its checkpoint.
            android.widget.Toast
                    .makeText(ApplicationLoader.applicationContext,
                              LocaleController.getString(R.string.RovegramJobOtherAccount),
                              android.widget.Toast.LENGTH_LONG)
                    .show();
            return null;
        }
        if (current != null && !terminal(current.state))
            return null;
        if (!supported(dialog) || from > to || mask == 0 || export && !canExport(account, dialog))
            return null;
        if (current != null)
            current.cleanFiles();
        current = new RovegramChatJob(account, dialog, title, export, mask, from, to, format, destination,
                                    System.currentTimeMillis(), UserConfig.getInstance(account).getClientUserId());
        current.cleanOrphans();
        current.resumeState = current.state;
        current.changed();
        if (!RovegramChatTaskService.start())
            current.pause(LocaleController.getString(R.string.RovegramJobStartFailed));
        return current;
    }

    public void resume() {
        if (state != State.PAUSED || !allowed())
            return;
        error = "";
        started = false;
        attempts = 0;
        state = resumeState == State.COOLING ? (export           ? State.EXPORTING
                                                : cursor < total ? State.DELETING
                                                                 : State.SCANNING)
                                             : resumeState;
        if (state == null || terminal(state))
            state = export ? State.EXPORTING : State.SCANNING;
        changed();
        if (!RovegramChatTaskService.start())
            pause(LocaleController.getString(R.string.RovegramJobStartFailed));
    }

    public void start() {
        if (started || !running(state))
            return;
        started = true;
        if (!allowed()) {
            cancel();
            return;
        }
        if (cooldownUntil > System.currentTimeMillis()) {
            cool(cooldownUntil - System.currentTimeMillis());
            return;
        }
        step();
    }

    public void pause(String why) {
        if (terminal(state))
            return;
        if (state != State.PAUSED && state != State.COOLING)
            resumeState = state;
        stopPending();
        state = State.PAUSED;
        error = why;
        started = false;
        changed();
    }

    public void cancel() {
        if (terminal(state))
            return;
        stopPending();
        state = State.CANCELLED;
        started = false;
        cleanFiles();
        changed();
    }

    private void stopPending() {
        generation++;
        if (request != 0)
            cm().cancelRequest(request, true);
        request = 0;
        if (timer != null)
            AndroidUtilities.cancelRunOnUIThread(timer);
        if (watchdog != null)
            AndroidUtilities.cancelRunOnUIThread(watchdog);
        timer = watchdog = null;
    }

    private void cleanOrphans() {
        final File directory = spool.getParentFile();
        io.postRunnable(() -> {
            File[] files = directory.listFiles();
            if (files == null)
                return;
            for (File file : files) {
                // Only files created by this component, never a recursive cache/media wipe.
                if (file.isFile() && file.getName().matches("(?:candidates|export)-[0-9]+") && !file.equals(spool) &&
                    !file.equals(output))
                    file.delete();
            }
        });
    }

    private void cleanFiles() {
        io.postRunnable(() -> {
            spool.delete();
            output.delete();
        });
    }

    private void later(long delay) {
        final int gen = generation;
        timer = () -> {
            timer = null;
            if (gen == generation && running(state))
                step();
        };
        AndroidUtilities.runOnUIThread(timer, delay);
    }

    private void cool(long delay) {
        if (state != State.COOLING)
            resumeState = state;
        cooldownUntil = System.currentTimeMillis() + delay;
        state = State.COOLING;
        changed();
        timer = () -> {
            timer = null;
            if (state != State.COOLING)
                return;
            state = resumeState;
            cooldownUntil = 0;
            changed();
            step();
        };
        AndroidUtilities.runOnUIThread(timer, delay);
    }

    private void error(TLRPC.TL_error error) {
        String message = error == null ? "TIMEOUT" : error.text;
        int wait = cooldown(message);
        if (wait > 0) {
            cool(wait * 1000L);
            return;
        }
        if (++attempts <= 3 && (error == null || error.code < 0 || error.code >= 500)) {
            later(1000L << attempts);
            return;
        }
        pause(LocaleController.getString(R.string.RovegramJobRetryInfo) + "\n" + message);
    }

    private interface Response {
        void accept(TLObject response);
    }

    private void send(TLObject req, Response success) {
        if (!allowed()) {
            cancel();
            return;
        }
        final int gen = ++generation;
        watchdog = () -> {
            if (gen != generation || !running(state))
                return;
            cm().cancelRequest(request, true);
            request = 0;
            generation++;
            error(null);
        };
        AndroidUtilities.runOnUIThread(watchdog, 45_000);
        request = cm().sendRequest(req, (response, err) -> AndroidUtilities.runOnUIThread(() -> {
            if (gen != generation || !running(state))
                return;
            if (!ownerValid()) {
                cancel();
                return;
            }
            request = 0;
            AndroidUtilities.cancelRunOnUIThread(watchdog);
            watchdog = null;
            if (err != null || response == null) {
                error(err);
                return;
            }
            attempts = 0;
            success.accept(response);
        }));
    }

    private void step() {
        if (!allowed()) {
            cancel();
            return;
        }
        if (state == State.COPYING) {
            copyExport();
            return;
        }
        if (state == State.DELETING) {
            deleteNext();
            return;
        }
        if (state != State.SCANNING && state != State.EXPORTING)
            return;
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = mc().getInputPeer(dialog);
        req.limit = PAGE;
        req.offset_id = offset;
        req.max_id = snapshot == 0 ? 0 : snapshot == Integer.MAX_VALUE ? Integer.MAX_VALUE : snapshot + 1;
        send(req, response -> {
            if (!(response instanceof TLRPC.messages_Messages)) {
                pause("INVALID_RESPONSE");
                return;
            }
            TLRPC.messages_Messages result = (TLRPC.messages_Messages)response;
            mc().putUsers(result.users, false);
            mc().putChats(result.chats, false);
            processPage(new ArrayList<>(result.messages));
        });
    }

    public static int category(TLRPC.Message m) {
        if (m.media instanceof TLRPC.TL_messageMediaPoll)
            return POLL;
        if (m.media == null || m.media instanceof TLRPC.TL_messageMediaEmpty ||
            m.media instanceof TLRPC.TL_messageMediaWebPage)
            return TEXT;
        if (m.media instanceof TLRPC.TL_messageMediaPhoto || m.media instanceof TLRPC.TL_messageMediaDocument)
            return MEDIA;
        return OTHER;
    }

    public static boolean own(TLRPC.Message m, long owner, boolean channel) {
        // Never infer authorship of anonymous/channel posts from message.out.
        return m.from_id != null && m.from_id.user_id == owner || !channel && m.from_id == null && m.out;
    }

    public static boolean hasOwnReaction(TLRPC.Message m) {
        if (m.reactions == null)
            return false;
        for (TLRPC.ReactionCount r : m.reactions.results)
            if ((r.flags & 1) != 0 && !(r.reaction instanceof TLRPC.TL_reactionPaid))
                return true;
        return false;
    }

    private void processPage(ArrayList<TLRPC.Message> page) {
        int next = offset, top = snapshot;
        boolean end = page.isEmpty();
        StringBuilder candidates = new StringBuilder(), html = new StringBuilder();
        int found = 0, visited = 0;
        TLRPC.Chat chat = dialog < 0 ? mc().getChat(-dialog) : null;
        for (TLRPC.Message m : page) {
            if (m.id <= 0)
                continue;
            if (top == 0 || offset == 0)
                top = Math.max(top, m.id);
            next = next == 0 ? m.id : Math.min(next, m.id);
            visited++;
            // Imported histories need not have monotonically decreasing dates. Filter each message,
            // and paginate by ID until the server ends history instead of cutting off on one date.
            if (m.date < from)
                continue;
            if (!inRange(m.date, from, to) || m instanceof TLRPC.TL_messageService ||
                m instanceof TLRPC.TL_messageEmpty)
                continue;
            if (export) {
                if ((category(m) & mask) == 0 || m.noforwards || m.ttl_period > 0 ||
                    m.media != null && m.media.ttl_seconds > 0)
                    continue;
                html.append(exportRecord(m));
                found++;
            } else {
                boolean delete = own(m, owner, ChatObject.isChannel(chat)) && (category(m) & mask) != 0 &&
                                 MessageObject.canDeleteMessage(account, false, m, chat);
                if (delete) {
                    candidates.append('m').append(m.id).append('\n');
                    found++;
                } else if ((mask & REACTIONS) != 0 && hasOwnReaction(m)) {
                    candidates.append('r').append(m.id).append('\n');
                    found++;
                }
            }
        }
        if (next == offset)
            end = true;
        if (total + found > MAX_CANDIDATES) {
            pause(LocaleController.getString(R.string.RovegramJobNarrowRange));
            return;
        }
        final int nextOffset = next, newSnapshot = top, add = found, scan = visited;
        final boolean finished = end;
        final int gen = generation;
        io.postRunnable(() -> {
            Exception failure = null;
            long written = committedBytes;
            try {
                File file = export ? output : spool;
                if (committedBytes > 0 && (!file.exists() || file.length() < committedBytes))
                    throw new IOException("INCOMPLETE_CHECKPOINT");
                try (RandomAccessFile checkpoint = new RandomAccessFile(file, "rw")) {
                    checkpoint.setLength(committedBytes);
                }
                if (export) {
                    if (committedBytes == 0 && "HTML".equals(format))
                        write(output,
                              "<!doctype html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><title>Chat export</title><h1>" +
                                      escape(title) + "</h1>\n",
                              false);
                    if (output.length() + html.length() * 4L > MAX_EXPORT_BYTES)
                        throw new IOException("EXPORT_SIZE_LIMIT");
                    write(output, html.toString(), true);
                } else
                    write(spool, candidates.toString(), true);
                written = file.length();
            } catch (Exception e) {
                failure = e;
            }
            final Exception problem = failure;
            final long durableBytes = written;
            AndroidUtilities.runOnUIThread(() -> {
                if (gen != generation || !running(state))
                    return;
                if (problem != null) {
                    FileLog.e(problem);
                    pause(LocaleController.getString(R.string.RovegramJobStorageError));
                    return;
                }
                committedBytes = durableBytes;
                snapshot = newSnapshot;
                offset = nextOffset;
                total += add;
                scanned += scan;
                if (finished)
                    state = export ? State.COPYING : State.DELETING;
                resumeState = state;
                changed();
                later(650);
            });
        });
    }

    private String exportRecord(TLRPC.Message m) {
        String body = m.message == null ? "" : m.message;
        String metadata = "";
        if (category(m) != TEXT) {
            String name = m.media instanceof TLRPC.TL_messageMediaDocument && m.media.document != null
                                  ? FileLoader.getDocumentFileName(m.media.document)
                                  : m.media.getClass().getSimpleName().replace("TL_messageMedia", "");
            metadata = "<p>[" + escape(name) + "]</p>";
        }
        if ("TXT".equals(format))
            return m.id + " · " + LocaleController.formatDateChat(m.date) + "\n" + body +
                    (metadata.isEmpty() ? "" : "\n[media]") + "\n\n";
        return "<article id=\"m" + m.id + "\"><small>" + m.id + " · " +
                escape(LocaleController.formatDateChat(m.date)) + " · " +
                escape(m.from_id == null ? "" : Long.toString(MessageObject.getPeerId(m.from_id))) +
                "</small><p style=\"white-space:pre-wrap\">" + escape(body) + "</p>" + metadata + "</article>\n";
    }

    private static void write(File f, String s, boolean append) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f, append)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
    }

    private void deleteNext() {
        if (cursor >= total) {
            state = State.DONE;
            error = "";
            cleanFiles();
            changed();
            return;
        }
        final int gen = generation;
        io.postRunnable(() -> {
            ArrayList<Integer> ids = new ArrayList<>();
            boolean reaction = false;
            Exception failure = null;
            long nextReadOffset = deleteReadOffset;
            try (RandomAccessFile reader = new RandomAccessFile(spool, "r")) {
                if (reader.length() < committedBytes || deleteReadOffset > committedBytes)
                    throw new IOException("INCOMPLETE_CHECKPOINT");
                reader.seek(deleteReadOffset);
                String line;
                while (ids.size() < BATCH && reader.getFilePointer() < committedBytes &&
                       (line = reader.readLine()) != null) {
                    boolean r = line.charAt(0) == 'r';
                    if (!ids.isEmpty() && (reaction || r))
                        break;
                    reaction = r;
                    ids.add(Integer.parseInt(line.substring(1)));
                    nextReadOffset = reader.getFilePointer();
                    if (r)
                        break;
                }
                if (ids.isEmpty())
                    throw new IOException("INCOMPLETE_CHECKPOINT");
            } catch (Exception e) {
                failure = e;
            }
            final long acknowledgedOffset = nextReadOffset;
            final boolean reactions = reaction;
            final Exception problem = failure;
            AndroidUtilities.runOnUIThread(() -> {
                if (gen != generation || state != State.DELETING)
                    return;
                if (problem != null) {
                    pause(LocaleController.getString(R.string.RovegramJobStorageError));
                    return;
                }
                deleteBatch(ids, reactions, acknowledgedOffset);
            });
        });
    }

    private void deleteBatch(ArrayList<Integer> ids, boolean reaction, long acknowledgedOffset) {
        TLObject req;
        TLRPC.Chat chat = dialog < 0 ? mc().getChat(-dialog) : null;
        if (reaction) {
            TLRPC.TL_messages_sendReaction r = new TLRPC.TL_messages_sendReaction();
            r.peer = mc().getInputPeer(dialog);
            r.msg_id = ids.get(0);
            r.flags |= 1;
            req = r;
        } else if (ChatObject.isChannel(chat)) {
            TLRPC.TL_channels_deleteMessages r = new TLRPC.TL_channels_deleteMessages();
            r.channel = mc().getInputChannel(chat);
            r.id = ids;
            req = r;
        } else {
            TLRPC.TL_messages_deleteMessages r = new TLRPC.TL_messages_deleteMessages();
            r.id = ids;
            r.revoke = true;
            req = r;
        }
        send(req, response -> {
            if (response instanceof TLRPC.Updates)
                mc().processUpdates((TLRPC.Updates)response, false);
            else if (response instanceof TLRPC.TL_messages_affectedMessages) {
                TLRPC.TL_messages_affectedMessages result = (TLRPC.TL_messages_affectedMessages)response;
                if (ChatObject.isChannel(chat))
                    mc().processNewChannelDifferenceParams(result.pts, result.pts_count, chat.id);
                else
                    mc().processNewDifferenceParams(-1, result.pts, -1, result.pts_count);
            } else {
                pause("INVALID_RESPONSE");
                return;
            }
            if (!reaction)
                mc().deleteMessages(ids, null, null, dialog, 0, true, 0, true);
            deleteReadOffset = acknowledgedOffset;
            cursor += ids.size();
            done += ids.size();
            changed();
            later(750);
        });
    }

    private void copyExport() {
        final int gen = generation;
        watchdog = () -> {
            if (gen == generation && state == State.COPYING)
                pause(LocaleController.getString(R.string.RovegramJobStorageError));
        };
        AndroidUtilities.runOnUIThread(watchdog, 120_000);
        io.postRunnable(() -> {
            Exception failure = null;
            try {
                if (!output.exists() || output.length() != committedBytes)
                    throw new IOException("INCOMPLETE_CHECKPOINT");
            } catch (Exception e) {
                failure = e;
            }
            if (failure == null)
                try (InputStream in = new FileInputStream(output);
                     OutputStream out = ApplicationLoader.applicationContext.getContentResolver().openOutputStream(
                             Uri.parse(destination), "wt")) {
                    if (out == null)
                        throw new IOException("NO_OUTPUT");
                    byte[] buffer = new byte[32 * 1024];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        if (gen != generation || !ownerValid())
                            throw new IOException("CANCELLED");
                        out.write(buffer, 0, n);
                    }
                    out.flush();
                } catch (Exception e) {
                    failure = e;
                }
            final Exception problem = failure;
            AndroidUtilities.runOnUIThread(() -> {
                if (gen != generation || state != State.COPYING)
                    return;
                AndroidUtilities.cancelRunOnUIThread(watchdog);
                watchdog = null;
                if (problem != null) {
                    FileLog.e(problem);
                    pause(LocaleController.getString(R.string.RovegramJobStorageError));
                    return;
                }
                done = total;
                state = State.DONE;
                error = "";
                cleanFiles();
                changed();
            });
        });
    }

    public String status() {
        int key = state == State.SCANNING || state == State.EXPORTING ? R.string.RovegramJobScanning
                  : state == State.COOLING                            ? R.string.RovegramJobCooling
                  : state == State.PAUSED                             ? R.string.RovegramJobPaused
                  : state == State.DONE                               ? R.string.RovegramJobDone
                  : state == State.CANCELLED                          ? R.string.RovegramJobCancelled
                  : export                                            ? R.string.RovegramExportChat
                                                                      : R.string.RovegramDeleteMine;
        String progress =
                state == State.SCANNING || state == State.EXPORTING ? String.valueOf(scanned) : done + "/" + total;
        return LocaleController.getString(key) + " · " + progress;
    }

    public static RovegramChatJob active() {
        return current;
    }
}
