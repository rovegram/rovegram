package org.telegram.messenger;

/** Local product limits. Server request limits remain independent of UI selection. */
public final class RovegramLimits {
    private RovegramLimits() {}

    public static final int SELECTED_MESSAGES = 300;
    public static final int FORWARD_REQUEST_MESSAGES = 100;
}
