package org.telegram.ui.Components.FloatingDebug;


import org.telegram.messenger.SharedConfig;
import org.telegram.ui.Components.AnimationProperties;
import org.telegram.ui.LaunchActivity;

public class FloatingDebugController {
    /** Clear the persisted overlay setting left by older builds. */
    public static void disableLegacyOverlay() {
        if (SharedConfig.isFloatingDebugActive) {
            SharedConfig.isFloatingDebugActive = false;
            SharedConfig.saveConfig();
        }
    }

    public static boolean isActive() { return false; }
    public static boolean onBackPressed(boolean invoked) { return false; }
    public static void onDestroy() { }

    // Retain upstream call signatures, without constructing a developer overlay.
    public static void setActive(LaunchActivity activity, boolean active) { disableLegacyOverlay(); }
    public static void setActive(LaunchActivity activity, boolean active, boolean saveConfig) { disableLegacyOverlay(); }

    public static class DebugItem {
        final CharSequence title;
        final DebugItemType type;
        Runnable action;
        float from;
        float to;
        AnimationProperties.FloatProperty floatProperty;

        public DebugItem(CharSequence title, Runnable action) {
            this.type = DebugItemType.SIMPLE;
            this.title = title;
            this.action = action;
        }

        public DebugItem(CharSequence title) {
            this.type = DebugItemType.HEADER;
            this.title = title;
        }

        public DebugItem(CharSequence title, float from, float to, AnimationProperties.FloatProperty callback) {
            this.type = DebugItemType.SEEKBAR;
            this.title = title;
            this.from = from;
            this.to = to;
            this.floatProperty = callback;
        }
    }

    public enum DebugItemType {
        SIMPLE,
        HEADER,
        SEEKBAR
    }
}
