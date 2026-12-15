package org.telegram.messenger;

/** Small, pure transport rules. No account, UI or network ownership here. */
public final class RovegramChatJobPolicy {
    public static final int TEXT = 1, MEDIA = 2, POLL = 4, OTHER = 8, REACTIONS = 16;
    public static final int PAGE = 100, BATCH = 50, MAX_CANDIDATES = 100_000;
    public static final long MAX_EXPORT_BYTES = 100L * 1024 * 1024;

    public enum State { SCANNING, DELETING, EXPORTING, COPYING, COOLING, PAUSED, DONE, CANCELLED }

    private RovegramChatJobPolicy() {}

    public static boolean terminal(State state) {
        return state == State.DONE || state == State.CANCELLED;
    }

    public static boolean running(State state) {
        return !terminal(state) && state != State.PAUSED;
    }

    public static boolean inRange(int date, int from, int to) {
        return date >= from && date <= to;
    }

    public static int cooldown(String error) {
        if (error == null || !(error.startsWith("FLOOD_WAIT_") || error.startsWith("FLOOD_PREMIUM_WAIT_")))
            return 0;
        try {
            return Math.max(1, Integer.parseInt(error.substring(error.lastIndexOf('_') + 1)));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    public static String escape(String value) {
        return value == null ? ""
                             : value.replace("&", "&amp;")
                                       .replace("<", "&lt;")
                                       .replace(">", "&gt;")
                                       .replace("\"", "&quot;")
                                       .replace("'", "&#39;");
    }
}
