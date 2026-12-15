package org.telegram.messenger;

/** Delay in milliseconds; -1 means a permanent error. Never shortens server cooldowns. */
public final class ForwardRetryPolicy {
    private ForwardRetryPolicy() {}

    public static long delay(int code, String text, int attempt) {
        if (text != null && (text.startsWith("FLOOD_WAIT_") || text.startsWith("SLOWMODE_WAIT_"))) {
            try {
                return Math.max(1000L,
                                Math.multiplyExact(Long.parseLong(text.substring(text.lastIndexOf('_') + 1)), 1000L));
            } catch (RuntimeException invalid) {
                return -1;
            }
        }
        if (code >= 500 || code < 0 || "TIMEOUT".equals(text))
            return 5000L << Math.min(attempt, 5);
        return -1;
    }
}
