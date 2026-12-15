package org.telegram.messenger;

/** Device-wide downloaded-model budget. Worker and memory-cache limits are independent. */
public final class RovegramTranslationModelPolicy {
    public static final int DEFAULT_LIMIT = 8;
    public static final int UNLIMITED = 0;

    private RovegramTranslationModelPolicy() {}

    public static int[] choices() {
        return new int[] {4, 8, 16, UNLIMITED};
    }

    public static int normalize(int limit) {
        return limit == 4 || limit == 8 || limit == 16 || limit == UNLIMITED ? limit : DEFAULT_LIMIT;
    }

    public static boolean allows(int installed, int missing, int configuredLimit) {
        if (installed < 0 || missing < 0) {
            return false;
        }
        int limit = normalize(configuredLimit);
        // Existing models remain usable after a user lowers the download budget.
        return missing == 0 || limit == UNLIMITED || installed + (long)missing <= limit;
    }
}
