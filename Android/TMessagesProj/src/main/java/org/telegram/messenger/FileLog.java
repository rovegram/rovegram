/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

/** Logging API used by the client and its network bindings. No payload is retained. */
public final class FileLog {
    private static final FileLog INSTANCE = new FileLog();

    public static FileLog getInstance() { return INSTANCE; }
    public static String getNetworkLogPath() { return ""; }
    public static String getTonlibLogPath() { return ""; }
    public static void ensureInitied() {}
    public static void cleanupLogs() {}
    public static void disableGson(boolean disable) {}
    public static void dumpResponseAndRequest(int account, TLObject request, TLObject response,
            TLRPC.TL_error error, long requestMsgId, long startRequestTimeInMillis, int requestToken) {}
    public static void dumpUnparsedMessage(TLObject message, long messageId, int account) {}
    public static void dumpANR() {}
    public void dumpMemory(boolean force) {}
    public static void d(String message) {}
    public static void w(String message) {}
    public static void e(String message) {}
    public static void e(String message, Throwable error) {}
    public static void e(Throwable error) {}
    public static void e(Throwable error, boolean report) {}
    public static void fatal(Throwable error) {}
    public static void fatal(Throwable error, boolean report) {}

    public static class IgnoreSentException extends Exception {
        public IgnoreSentException(String message) {
            super(message);
        }
    }
}
