package org.telegram.messenger;

import android.app.DownloadManager;
import android.content.Context;
import android.database.Cursor;
import com.google.mlkit.common.model.RemoteModel;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/** Optional read-only bridge to the exact SDK-owned system download; no invented percentages. */
public final class RovegramModelDownloadProgress {
    private static Object sdkPreferences;
    private static Method getDownloadingId;
    private static boolean unavailable;

    private RovegramModelDownloadProgress() {}

    public static final class Snapshot {
        public final int percent;
        public final boolean waiting;

        public Snapshot(int percent, boolean waiting) {
            this.percent = percent;
            this.waiting = waiting;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other)
                return true;
            if (!(other instanceof Snapshot))
                return false;
            Snapshot snapshot = (Snapshot)other;
            return percent == snapshot.percent && waiting == snapshot.waiting;
        }

        @Override
        public int hashCode() {
            return 31 * percent + (waiting ? 1 : 0);
        }

        public static Snapshot fromBytes(long downloaded, long total, int status) {
            boolean waiting = status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_PAUSED;
            int percent =
                    downloaded >= 0 && total > 0 ? (int)Math.max(0, Math.min(100, downloaded * 100.0 / total)) : -1;
            return new Snapshot(percent, waiting);
        }
    }

    private static synchronized Long downloadId(String tag) {
        // English is ML Kit's built-in pivot; it has no standalone en_en system download.
        if ("en".equals(tag))
            return null;
        if (unavailable)
            return null;
        try {
            if (getDownloadingId == null) {
                // ML Kit has no public progress callback. This version-sensitive lookup must remain optional.
                Class<?> context = Class.forName("com.google.mlkit.common.sdkinternal.MlKitContext");
                Class<?> preferences = Class.forName("com.google.mlkit.common.sdkinternal.SharedPrefManager");
                sdkPreferences = preferences.getMethod("getInstance", context)
                                         .invoke(null, context.getMethod("getInstance").invoke(null));
                getDownloadingId = preferences.getMethod("getDownloadingModelId", RemoteModel.class);
            }
            return (Long)getDownloadingId.invoke(sdkPreferences, new TranslateRemoteModel.Builder(tag).build());
        } catch (java.lang.reflect.InvocationTargetException ignored) {
            // A model-specific SDK rejection must not disable tracking for every other language.
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            unavailable = true;
            sdkPreferences = null;
            getDownloadingId = null;
            return null;
        }
    }

    /** Off the UI thread; queries only IDs associated with the supplied SDK model identities. */
    public static Map<String, Snapshot> read(Context context, Collection<String> tags) {
        Map<String, Snapshot> snapshots = new HashMap<>();
        DownloadManager manager = (DownloadManager)context.getSystemService(Context.DOWNLOAD_SERVICE);
        if (manager == null)
            return snapshots;
        for (String tag : tags) {
            Long id = downloadId(tag);
            if (id == null)
                continue;
            try (Cursor cursor = manager.query(new DownloadManager.Query().setFilterById(id))) {
                if (cursor == null || !cursor.moveToFirst())
                    continue;
                int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                // Completed records are not active locks; the SDK still owns final installation/validation.
                if (status == DownloadManager.STATUS_FAILED || status == DownloadManager.STATUS_SUCCESSFUL)
                    continue;
                long done =
                        cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                long total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                snapshots.put(tag, Snapshot.fromBytes(done, total, status));
            } catch (RuntimeException ignored) {
                // Missing rows or provider restrictions mean unknown progress, never a made-up value.
            }
        }
        return snapshots;
    }
}
