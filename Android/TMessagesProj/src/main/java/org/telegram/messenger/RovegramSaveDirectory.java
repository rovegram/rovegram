package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** User-granted document tree; snapshotted by each batch so settings changes cannot move in-flight work. */
public final class RovegramSaveDirectory {
    private static SharedPreferences prefs(int account) {
        return ApplicationLoader.applicationContext.getSharedPreferences((org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_save_directory_") + account,
                                                                         Context.MODE_PRIVATE);
    }

    public static Uri get(int account) {
        String value = prefs(account).getString("tree", null);
        return value == null ? null : Uri.parse(value);
    }

    public static void set(int account, Uri tree) {
        if (tree == null)
            prefs(account).edit().remove("tree").apply();
        else
            prefs(account).edit().putString("tree", tree.toString()).apply();
    }

    public static String label(int account) {
        Uri uri = get(account);
        if (uri == null)
            return LocaleController.getString(R.string.RovegramBatchSaveDefaultDirectory);
        try {
            String id = DocumentsContract.getTreeDocumentId(uri);
            String path = id.substring(id.indexOf(':') + 1);
            while (path.endsWith("/"))
                path = path.substring(0, path.length() - 1);
            if (!path.isEmpty())
                return path.substring(path.lastIndexOf('/') + 1);
            return LocaleController.getString(id.startsWith("primary:") ? R.string.InternalStorage
                                                                        : R.string.ExternalStorage);
        } catch (Exception e) {
            String segment = uri.getLastPathSegment();
            return segment == null ? LocaleController.getString(R.string.RovegramBatchSaveChooseDirectory) : segment;
        }
    }

    public static Uri create(Uri tree, String name, String mime) throws Exception {
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        Uri result = DocumentsContract.createDocument(
                ApplicationLoader.applicationContext.getContentResolver(), parent,
                mime == null || mime.isEmpty() ? "application/octet-stream" : mime, new File(name).getName());
        if (result == null)
            throw new IOException("Cannot create document in selected save directory");
        return result;
    }

    public static void remove(Uri uri) {
        try {
            DocumentsContract.deleteDocument(ApplicationLoader.applicationContext.getContentResolver(), uri);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static boolean copy(Uri tree, File source, String name, String mime, BooleanSupplier cancelled)
            throws Exception {
        return copy(tree, source, name, mime, cancelled, null);
    }

    public static boolean copy(Uri tree, File source, String name, String mime, BooleanSupplier cancelled,
                               java.util.function.Consumer<Uri> saved) throws Exception {
        Uri target = create(tree, name, mime);
        boolean complete = false;
        try {
            try (FileInputStream input = new FileInputStream(source);
                 OutputStream output =
                         ApplicationLoader.applicationContext.getContentResolver().openOutputStream(target)) {
                if (output == null)
                    throw new IOException("Cannot open save destination");
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (cancelled.getAsBoolean())
                        return false;
                    output.write(buffer, 0, count);
                }
                output.flush();
            }
            complete = !cancelled.getAsBoolean();
        } finally {
            if (!complete)
                remove(target);
        }
        if (complete && saved != null)
            saved.accept(target);
        return complete;
    }
}
