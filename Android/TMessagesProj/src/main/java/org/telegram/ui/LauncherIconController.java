package org.telegram.ui;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;

public class LauncherIconController {
    public static void tryFixLauncherIconIfNeeded() {
        SharedPreferences preferences = ApplicationLoader.applicationContext.getSharedPreferences("mainconfig", Context.MODE_PRIVATE);
        // One migration for the new artwork pack; subsequent starts retain the user's chosen icon.
        if (!preferences.getBoolean("rovegram_icons_v1", false)) {
            if (setIcon(LauncherIcon.DEFAULT)) {
                preferences.edit().putBoolean("rovegram_icons_v1", true).apply();
            }
            return;
        }
        for (LauncherIcon icon : LauncherIcon.values()) {
            if (isEnabled(icon)) {
                setIcon(icon);
                return;
            }
        }

        setIcon(LauncherIcon.DEFAULT);
    }

    public static boolean isEnabled(LauncherIcon icon) {
        Context ctx = ApplicationLoader.applicationContext;
        int i = ctx.getPackageManager().getComponentEnabledSetting(icon.getComponentName(ctx));
        return i == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || i == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && icon == LauncherIcon.DEFAULT;
    }

    public static boolean setIcon(LauncherIcon icon) {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        try {
            // Enable the target first: there must always be at least one launchable entry.
            setState(pm, icon.getComponentName(ctx), PackageManager.COMPONENT_ENABLED_STATE_ENABLED);
            for (LauncherIcon other : LauncherIcon.values()) {
                if (other != icon) {
                    setState(pm, other.getComponentName(ctx), PackageManager.COMPONENT_ENABLED_STATE_DISABLED);
                }
            }
            // These historical aliases remain only to migrate existing installations safely.
            for (String key : new String[]{"TurboIcon", "NoxIcon"}) {
                setState(pm, new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key), PackageManager.COMPONENT_ENABLED_STATE_DISABLED);
            }
            return true;
        } catch (Exception error) {
            FileLog.e(error);
            return false;
        }
    }

    private static void setState(PackageManager manager, ComponentName component, int state) {
        if (manager.getComponentEnabledSetting(component) != state) {
            manager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP);
        }
    }

    public enum LauncherIcon {
        DEFAULT("DefaultIcon", R.drawable.rove_default_preview, android.R.color.transparent, R.string.AppIconDefault),
        ROVE_NIGHT("VintageIcon", R.drawable.rove_night_preview, android.R.color.transparent, R.string.RoveIconNight),
        ROVE_GOLD("AquaIcon", R.drawable.rove_gold_preview, android.R.color.transparent, R.string.RoveIconGold),
        ROVE_FLAT("PremiumIcon", R.drawable.rove_flat_preview, android.R.color.transparent, R.string.RoveIconFlat);

        public final String key;
        public final int background;
        public final int foreground;
        public final int title;
        public final boolean premium;

        private ComponentName componentName;

        public ComponentName getComponentName(Context ctx) {
            if (componentName == null) {
                componentName = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            }
            return componentName;
        }

        LauncherIcon(String key, int background, int foreground, int title) {
            this(key, background, foreground, title, false);
        }

        LauncherIcon(String key, int background, int foreground, int title, boolean premium) {
            this.key = key;
            this.background = background;
            this.foreground = foreground;
            this.title = title;
            this.premium = premium;
        }
    }
}
